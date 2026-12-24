import { randomBytes, randomUUID, timingSafeEqual } from "node:crypto";
import { once } from "node:events";
import { createConnection, createServer, type Server, type Socket } from "node:net";
import { createSecureContext, TLSSocket } from "node:tls";
import { z } from "zod";
import { pairingCode, type Identity } from "./identity.js";

export interface Endpoint {
  mode: "listen" | "connect";
  host: string;
  port: number;
}

const hello = z.object({
  type: z.literal("hello"),
  version: z.literal(2),
  token: z.string().regex(/^[a-zA-Z0-9_-]{22}$/),
  device: z.string().min(1).max(200),
  backend: z.enum(["accessibility", "shizuku", "root"]),
});
const capabilities = z.array(z.string().max(32)).max(32);
const rootStatus = z.enum(["off", "pending", "granted", "denied"]);
const screenOps = new Set(["screenshot", "inspect", "tap", "swipe", "key", "text", "launch"]);
// Both MCP and local IPC accept token arrays only. Android validates the full command catalog.
export const commandArgs = z.strictObject({
  argv: z.array(z.string().min(1).max(255).regex(/^[a-zA-Z0-9_./:-]+$/)).min(1).max(12)
    .describe('按 docs/commands.md 逐项传参，如 ["dumpsys","battery"]。支持 id、uptime、df、wm、指定 getprop、dumpsys 和 pm 查询。禁止脚本或拼接。'),
  privilege: z.enum(["shell", "root"]).default("shell")
    .describe("默认 shell。强行停止或预编译第三方应用需要 root，首次授权仅本次受控有效。"),
});
const result = z.discriminatedUnion("ok", [
  z.object({ ok: z.literal(true), data: z.record(z.string(), z.unknown()), image: z.string().optional() }),
  z.object({ ok: z.literal(false), error: z.string() }),
]);

export type Result = z.infer<typeof result>;

export interface BridgeClient {
  status(): Promise<object>;
  invite(): Promise<{ code: string; expiresAt: number }>;
  requestControl(): Promise<object>;
  disconnect(): Promise<void>;
  request(op: string, args: object, signal: AbortSignal): Promise<Result>;
  close(): void;
}

interface Control {
  owner: symbol;
  id: string;
  state: "awaiting_confirmation" | "ready" | "paused" | "releasing";
  timer?: NodeJS.Timeout;
  capabilities?: string[];
  rootState?: z.infer<typeof rootStatus>;
  pending?: {
    id: string;
    rootRequest: boolean;
    discarded?: boolean;
    resolve: (value: Result) => void;
    reject: (err: Error) => void;
  };
}

interface Session {
  socket: TLSSocket;
  device: string;
  backend: string;
  control?: Control;
}

function send(socket: TLSSocket, frame: object) {
  socket.write(JSON.stringify(frame) + "\n");
}

function cancelOperation(control: Control, reason: string) {
  control.pending?.reject(new Error(reason + "。操作可能已执行，请先核实结果。"));
  control.pending = undefined;
}

const deadlines = { approval: 60_000, idle: 300_000, release: 5_000, operation: 30_000 };

/** One phone connection, shared by independent local clients. */
export class Bridge {
  private readonly context;
  private readonly sockets = new Set<TLSSocket>();
  private listener?: Server;
  private dialing?: Socket;
  private retry?: NodeJS.Timeout;
  private retryMs = 1_000;
  private stopped = false;
  private session?: Session;
  private invitation?: { token: string; expiresAt: number };

  constructor(readonly endpoint: Endpoint, private readonly identity: Identity,
              private readonly limits = deadlines) {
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
      if (this.stopped) return;
      this.retry = setTimeout(() => this.dial(), this.retryMs);
      this.retryMs = Math.min(this.retryMs * 2, 8_000);
    });
  }

  private pair(socket: TLSSocket, message: unknown) {
    const parsed = hello.safeParse(message);
    if (!parsed.success) {
      socket.end('{"type":"error","error":"请检查手机和 Bridge 是否均为 0.2.0 或更高版本"}\n');
      return;
    }
    const { token, device, backend } = parsed.data;
    const matches = (candidate: string) => timingSafeEqual(Buffer.from(token), Buffer.from(candidate));
    const invitation = this.invitation;
    const redeem = invitation && invitation.expiresAt > Date.now() && matches(invitation.token);
    if (!redeem && !matches(this.identity.token)) {
      socket.end('{"type":"error","error":"配对码无效或邀请已过期，请重新配对"}\n');
      return;
    }
    // Consume once before replying. Only the phone redeeming the invitation needs the durable credential.
    if (redeem) this.invitation = undefined;
    this.retryMs = 1_000;
    this.session = { socket, device, backend };
    send(socket, { type: "paired", version: 2, token: redeem ? this.identity.token : undefined });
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
      if (this.session?.socket === socket) this.dropSession();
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
          if (socket.writableEnded || socket.destroyed) return;
          const msg = JSON.parse(partial);
          partial = "";
          const session = this.session;
          if (!session) {
            this.pair(socket, msg);
            if (!socket.writableEnded) heartbeat();
          } else if (session.socket !== socket) {
            return socket.destroy();
          } else if (msg.type === "ping") {
            heartbeat();
            send(socket, { type: "pong" });
          } else {
            this.receive(session, msg);
          }
        }
      } catch {
        socket.destroy();
      }
    });
  }

  private receive(session: Session, msg: Record<string, unknown>) {
    const control = session.control;
    // Delayed approvals and results cannot start or affect a subsequent control session.
    if (!control) return;
    if (msg.type === "standby" && msg.id === control.id) {
      clearTimeout(control.timer);
      cancelOperation(control, "手机已结束受控");
      session.control = undefined;
    } else if (msg.type === "ready" && msg.id === control.id && control.state === "awaiting_confirmation") {
      const offered = capabilities.parse(msg.capabilities);
      const command = (session.backend === "shizuku" || session.backend === "root") && offered.includes("command");
      const root = command && session.backend === "root" && offered.includes("root_command");
      control.capabilities = offered.filter(op => screenOps.has(op) ||
        (op === "command" && command) || (op === "root_command" && root));
      if (root) control.rootState = "off";
      control.state = "ready";
      this.arm(session, control, this.limits.idle);
    } else if (msg.type === "root_status" && msg.id === control.id && control.rootState !== undefined &&
        (control.state === "ready" || control.state === "paused")) {
      const update = rootStatus.safeParse(msg.state);
      if (!update.success) return;
      control.rootState = update.data;
      // A phone decision can arrive before the initiating operation's reply.
      if (control.pending) control.pending.rootRequest = false;
    } else if (msg.type === "paused" && control.state === "ready") {
      control.state = "paused";
      // Do not dispatch another request after resume until the old operation returns.
      if (control.pending) control.pending.discarded = true;
    } else if (msg.type === "resumed" && control.state === "paused") {
      control.state = "ready";
      this.arm(session, control, this.limits.idle);
    } else if (msg.type === "result" && control.pending && msg.id === control.pending.id) {
      if (control.pending.discarded) control.pending.reject(new Error("操作期间手机已暂停，请恢复后核对结果。"));
      else {
        const reply = result.parse(msg);
        if (control.pending.rootRequest && reply.ok && reply.data.state === "awaiting_root" && reply.data.executed === false) {
          control.rootState = "pending";
        }
        control.pending.resolve(reply);
      }
      control.pending = undefined;
    }
  }

  private arm(session: Session, control: Control, delay: number) {
    clearTimeout(control.timer);
    control.timer = setTimeout(() => this.release(session, control), delay);
  }

  private release(session: Session, control: Control) {
    if (session.control !== control || control.state === "releasing") return;
    clearTimeout(control.timer);
    control.state = "releasing";
    cancelOperation(control, "控制权已释放");
    send(session.socket, { type: "release", id: control.id });
    // Until standby is acknowledged nobody can take over the old phone-side engine.
    control.timer = setTimeout(() => session.socket.destroy(), this.limits.release);
  }

  private dropSession() {
    const control = this.session?.control;
    if (control) {
      clearTimeout(control.timer);
      cancelOperation(control, "手机连接已断开");
    }
    this.session = undefined;
  }

  status(owner?: symbol) {
    const { device, backend, control } = this.session ?? {};
    const other = control && owner && control.owner !== owner;
    const state = !this.session ? "disconnected" : other ? "busy" : control?.state ?? "standby";
    const capabilities = state === "ready" || state === "paused" ? control?.capabilities : undefined;
    const rootState = capabilities && control?.owner === owner ? control?.rootState : undefined;
    return { ...this.endpoint, state, device, backend, capabilities, rootState };
  }

  client(): BridgeClient {
    const owner = Symbol();
    let closed = false;
    const check = () => {
      if (closed || this.stopped) throw new Error("Bridge 客户端已关闭");
    };
    const release = () => {
      const session = this.session;
      if (session?.control?.owner === owner) this.release(session, session.control);
    };
    return {
      status: async () => {
        check();
        return this.status(owner);
      },
      invite: async () => {
        check();
        const token = randomBytes(16).toString("base64url");
        const expiresAt = Date.now() + 300_000;
        this.invitation = { token, expiresAt };
        return { code: pairingCode({ ...this.identity, token }), expiresAt };
      },
      requestControl: async () => {
        check();
        const session = this.session;
        if (session && !session.control) {
          const control: Control = { id: randomUUID(), owner, state: "awaiting_confirmation" };
          session.control = control;
          this.arm(session, control, this.limits.approval);
          send(session.socket, { type: "control", id: control.id });
        }
        return this.status(owner);
      },
      request: async (op, args, signal) => {
        check();
        return this.request(owner, op, args, signal);
      },
      disconnect: async () => {
        check();
        const control = this.session?.control;
        if (control && control.owner !== owner) throw new Error("无法释放其他客户端的控制权");
        release();
      },
      close: () => {
        closed = true;
        release();
      },
    };
  }

  private async request(owner: symbol, op: string, args: object, signal: AbortSignal): Promise<Result> {
    const session = this.session;
    const control = session?.control;
    if (!session || !control) throw new Error("请先用 adrive_status 检查手机，待命时调用 adrive_request_control。");
    if (control.owner !== owner) throw new Error("手机正在由其他客户端操控。");
    if (control.state === "paused") throw new Error("手机已暂停受控模式，请等待用户在手机上恢复。");
    if (control.state !== "ready") throw new Error("请等待手机授权，只有 ready 状态可以操作。");
    if (control.rootState === "pending") throw new Error("正在等待手机验证 Root，请查看 adrive_status 或释放控制权。");
    // root_command advertises the ability to request verification, never a callable operation.
    if (op === "root_command" || !control.capabilities?.includes(op)) throw new Error("当前授权模式不支持此操作。");
    if (control.pending) throw new Error("请等待上一次操作完成。");
    let rootRequest = false;
    if (op === "command") {
      const parsed = commandArgs.parse(args);
      if (parsed.privilege === "root") {
        if (control.rootState === undefined) throw new Error("当前模式未开放 Root 命令。");
        if (control.rootState === "denied") throw new Error("手机已拒绝 Root，请勿重复申请。");
        rootRequest = true;
      }
      args = parsed;
    }
    signal.throwIfAborted();
    this.arm(session, control, this.limits.idle);
    const id = randomUUID();
    const abort = () => {
      if (control.pending?.id === id) this.release(session, control);
    };
    const timeout = setTimeout(abort, this.limits.operation);
    signal.addEventListener("abort", abort, { once: true });
    try {
      return await new Promise<Result>((resolve, reject) => {
        control.pending = { id, rootRequest, resolve, reject };
        send(session.socket, { type: "request", id, op, args });
      });
    } finally {
      clearTimeout(timeout);
      signal.removeEventListener("abort", abort);
    }
  }

  stop() {
    this.stopped = true;
    clearTimeout(this.retry);
    this.listener?.close();
    this.dialing?.destroy();
    this.invitation = undefined;
    this.dropSession();
    for (const socket of this.sockets) socket.destroy();
  }
}
