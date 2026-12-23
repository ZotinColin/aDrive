import { randomUUID, timingSafeEqual } from "node:crypto";
import { once } from "node:events";
import { createConnection, createServer, type Server, type Socket } from "node:net";
import { createSecureContext, TLSSocket } from "node:tls";
import { z } from "zod";
import type { Identity } from "./identity.js";

export interface Endpoint {
  mode: "listen" | "connect";
  host: string;
  port: number;
}

const hello = z.object({
  type: z.literal("hello"),
  version: z.literal(1),
  token: z.string().regex(/^[a-zA-Z0-9_-]{22}$/),
  device: z.string().min(1).max(200),
  backend: z.enum(["accessibility", "shizuku", "root"]),
});
const ready = z.object({
  type: z.literal("ready"),
  capabilities: z.array(z.string().max(32)).max(32),
});
const result = z.discriminatedUnion("ok", [
  z.object({ ok: z.literal(true), data: z.record(z.string(), z.unknown()), image: z.string().optional() }),
  z.object({ ok: z.literal(false), error: z.string() }),
]);

type Result = z.infer<typeof result>;
interface Session {
  socket: TLSSocket;
  device: string;
  backend: string;
  capabilities?: string[];
  paused: boolean;
  pending?: { id: string; resolve: (value: Result) => void; reject: (err: Error) => void };
}

function send(socket: TLSSocket, frame: object) {
  socket.write(JSON.stringify(frame) + "\n");
}

/** One locally approved device, regardless of which side initiated TCP. */
export class Bridge {
  private readonly context;
  private readonly sockets = new Set<TLSSocket>();
  private listener?: Server;
  private dialing?: Socket;
  private retry?: NodeJS.Timeout;
  private stopped = false;
  private session?: Session;

  constructor(readonly endpoint: Endpoint, private readonly identity: Identity) {
    this.context = createSecureContext({ cert: identity.cert, key: identity.key, minVersion: "TLSv1.2" });
  }

  async start() {
    const { mode, host, port } = this.endpoint;
    if (mode === "connect") {
      this.dial();
      return;
    }
    this.listener = createServer(socket => this.accept(socket));
    this.listener.maxConnections = 8;
    this.listener.listen({ host, port });
    await once(this.listener, "listening");
  }

  private dial() {
    const { host, port } = this.endpoint;
    const raw = this.dialing = createConnection({ host, port });
    raw.setTimeout(8_000, () => raw.destroy());
    raw.on("error", () => raw.destroy());
    raw.once("connect", () => {
      raw.setTimeout(0);
      this.accept(raw);
    });
    raw.once("close", () => {
      this.dialing = undefined;
      if (!this.stopped) this.retry = setTimeout(() => this.dial(), 3_000);
    });
  }

  private accept(raw: Socket) {
    if (this.stopped || this.session) return raw.destroy();
    // The phone always pins the same MCP server certificate, even when listening.
    const socket = new TLSSocket(raw, { isServer: true, secureContext: this.context });
    this.sockets.add(socket);
    socket.disableRenegotiation();
    let deadline = setTimeout(() => socket.destroy(), 10_000);
    const heartbeat = () => {
      clearTimeout(deadline);
      deadline = setTimeout(() => socket.destroy(), 45_000);
    };
    socket.on("error", () => socket.destroy());
    socket.once("close", () => {
      clearTimeout(deadline);
      this.sockets.delete(socket);
      if (this.session?.socket === socket) this.disconnect();
    });

    let partial = "";
    socket.setEncoding("utf8");
    socket.on("data", (chunk: string) => {
      try {
        // Split each new chunk once, even for a multi-megabyte JPEG.
        const parts = chunk.split("\n");
        for (const [i, part] of parts.entries()) {
          const limit = this.session?.socket === socket ? 9 * 1024 * 1024 : 4096;
          if (partial.length + part.length > limit) return socket.destroy();
          partial += part;
          if (i === parts.length - 1) break;
          const msg = JSON.parse(partial);
          partial = "";
          const session = this.session;
          if (!session) {
            const { token, device, backend } = hello.parse(msg);
            if (!timingSafeEqual(Buffer.from(token), Buffer.from(this.identity.token))) return socket.destroy();
            this.session = { socket, device, backend, paused: false };
            heartbeat();
            send(socket, { type: "paired" });
          } else if (session.socket !== socket) {
            return socket.destroy();
          } else if (msg.type === "ping") {
            heartbeat();
            send(socket, { type: "pong" });
          } else if (!session.capabilities) {
            session.capabilities = ready.parse(msg).capabilities;
          } else if (msg.type === "paused" || msg.type === "resumed") {
            session.paused = msg.type === "paused";
          } else if (msg.type === "result" && session.pending && msg.id === session.pending.id) {
            session.pending.resolve(result.parse(msg));
            session.pending = undefined;
          } else {
            return socket.destroy();
          }
        }
      } catch {
        socket.destroy();
      }
    });
  }

  status() {
    const { device, backend, capabilities, paused } = this.session ?? {};
    let state = this.session ? "awaiting_confirmation" : "disconnected";
    if (capabilities) state = paused ? "paused" : "ready";
    return { ...this.endpoint, state, device, backend, capabilities };
  }

  async request(op: string, args: object, signal: AbortSignal): Promise<Result> {
    const session = this.session;
    if (!session?.capabilities) throw new Error("请先连接手机并在手机上确认启动受控模式。");
    if (session.paused) throw new Error("手机已暂停受控模式，请等待用户在手机上恢复。");
    if (!session.capabilities.includes(op)) throw new Error(`当前授权模式不支持 ${op}。`);
    if (session.pending) throw new Error("请等待上一次操作完成。");
    signal.throwIfAborted();
    const abort = () => this.disconnect();
    const timeout = setTimeout(abort, 30_000);
    signal.addEventListener("abort", abort, { once: true });
    try {
      return await new Promise<Result>((resolve, reject) => {
        const id = randomUUID();
        session.pending = { id, resolve, reject };
        send(session.socket, { type: "request", id, op, args });
      });
    } finally {
      clearTimeout(timeout);
      signal.removeEventListener("abort", abort);
    }
  }

  disconnect() {
    const session = this.session;
    this.session = undefined;
    session?.pending?.reject(new Error("连接已断开。刚才的操作可能已经执行，请先核实结果。"));
    session?.socket.destroy();
  }

  stop() {
    this.stopped = true;
    clearTimeout(this.retry);
    this.listener?.close();
    this.dialing?.destroy();
    this.disconnect();
    for (const socket of this.sockets) socket.destroy();
  }
}
