import { createHash, randomBytes } from "node:crypto";
import { once } from "node:events";
import { chmod, lstat, mkdir, readFile, unlink, writeFile } from "node:fs/promises";
import { createConnection, createServer, type Socket } from "node:net";
import { join } from "node:path";
import type { Bridge, BridgeClient, Result } from "./bridge.js";
import { version } from "./config.js";

// IPC is never exposed on the phone-facing network port. Unix uses a private
// directory. Windows named pipes additionally require a per-launch credential.
const windows = process.platform === "win32";
function pathFor(dir: string) {
  if (windows) return "\\\\.\\pipe\\adrive-" + createHash("sha256").update(dir.toLowerCase()).digest("hex");
  const path = join(dir, "bridge.sock");
  if (Buffer.byteLength(path) > 102) throw new Error("请使用较短的 --state-dir 路径。");
  return path;
}

export async function prepareDir(dir: string) {
  await mkdir(dir, { mode: 0o700, recursive: true });
  const stat = await lstat(dir);
  if (!stat.isDirectory() || (!windows && ((stat.mode & 0o077) || stat.uid !== process.getuid!()))) {
    throw new Error("请为 --state-dir 使用当前用户专有目录（权限 0700）。");
  }
}

type Packet = { id: number; method?: string; op?: string; args?: object; value?: unknown; error?: string; auth?: string };
function read(socket: Socket, max: number, receive: (packet: Packet) => void) {
  let pending = "";
  socket.setEncoding("utf8");
  socket.on("error", () => socket.destroy());
  socket.on("data", (chunk: string) => {
    try {
      for (const [i, part] of chunk.split("\n").entries()) {
        if (i) {
          const packet: Packet = JSON.parse(pending);
          if (!Number.isSafeInteger(packet.id)) return socket.destroy();
          receive(packet);
          pending = "";
        }
        pending += part;
        if (pending.length > max) return socket.destroy();
      }
    } catch {
      socket.destroy();
    }
  });
}

interface Lifetime {
  attach(socket: Socket): void;
  persistent(): void;
  status(): { idleSeconds: number; clients: number };
  stop(): void;
}

function serve(socket: Socket, client: BridgeClient, auth: string | undefined, lifetime: Lifetime) {
  const controller = new AbortController();
  socket.once("close", () => {
    controller.abort();
    client.close();
  });
  let inFlight = 0;
  async function call(p: Packet) {
    if (auth !== p.auth) return socket.destroy();
    if (++inFlight > 16) return socket.destroy();
    try {
      let value: unknown;
      switch (p.method) {
        case "attach": lifetime.attach(socket); break;
        case "persist": lifetime.persistent(); break;
        case "status": value = { ...await client.status(), ...lifetime.status(), version, pid: process.pid }; break;
        case "invite": value = await client.invite(); break;
        case "control": value = await client.requestControl(); break;
        case "release": await client.disconnect(); break;
        case "request":
          if (typeof p.op !== "string" || !p.args || typeof p.args !== "object") throw new Error("参数无效");
          value = await client.request(p.op, p.args, controller.signal);
          break;
        case "stop":
          socket.end(JSON.stringify({ id: p.id }) + "\n", lifetime.stop);
          return;
        default: throw new Error("未知请求");
      }
      if (!socket.destroyed) socket.write(JSON.stringify({ id: p.id, value }) + "\n");
    } catch (e) {
      if (!socket.destroyed) socket.write(JSON.stringify({ id: p.id, error: (e as Error).message }) + "\n");
    } finally {
      inFlight--;
    }
  }
  read(socket, 64 * 1024, packet => void call(packet));
}

export async function hostIpc(dir: string, init: () => Promise<Bridge>, idleSeconds: number) {
  const path = pathFor(dir);
  const auth = windows ? randomBytes(32).toString("hex") : undefined;
  const peers = new Set<Socket>();
  let bridge: Bridge | undefined;
  let stopping = false;
  // Only authenticated MCP transports count. Status probes, phone heartbeats
  // and a pending approval must never keep an unattended Bridge alive.
  const clients = new Set<Socket>();
  let idle: NodeJS.Timeout | undefined;
  function scheduleExit() {
    if (!stopping && idleSeconds && !clients.size) {
      clearTimeout(idle);
      idle = setTimeout(stop, idleSeconds * 1000);
    }
  }
  const lifetime: Lifetime = {
    attach(socket) {
      if (clients.has(socket)) return;
      clearTimeout(idle);
      clients.add(socket);
      socket.once("close", () => {
        clients.delete(socket);
        scheduleExit();
      });
    },
    persistent() { clearTimeout(idle); idleSeconds = 0; },
    status: () => ({ idleSeconds, clients: clients.size }),
    stop,
  };
  const server = createServer({ pauseOnConnect: true }, socket => {
    peers.add(socket);
    socket.on("error", () => socket.destroy());
    socket.once("close", () => peers.delete(socket));
    if (bridge) attach(socket, bridge);
  });
  function attach(socket: Socket, active: Bridge) {
    serve(socket, active.client(), auth, lifetime);
    socket.resume();
  }
  function stop() {
    if (stopping) return;
    stopping = true;
    clearTimeout(idle);
    server.close();
    for (const peer of peers) peer.destroy();
    bridge?.stop();
  }
  // Never remove a live socket or a regular file after an unclean shutdown.
  if (!windows && (await lstat(path).catch(() => null))?.isSocket()) {
    const probe = createConnection(path);
    try {
      await once(probe, "connect");
      throw new Error("Bridge 已运行。");
    } catch (e) {
      if ((e as NodeJS.ErrnoException).code !== "ECONNREFUSED") throw e;
      await unlink(path);
    } finally {
      probe.destroy();
    }
  }
  server.maxConnections = 32;
  server.listen(path);
  await once(server, "listening");
  try {
    if (auth) await writeFile(join(dir, "bridge.auth"), auth, { mode: 0o600 });
    else await chmod(path, 0o600);
    bridge = await init();
    scheduleExit();
    for (const peer of peers) attach(peer, bridge);
    process.once("SIGTERM", stop);
    process.once("SIGINT", stop);
  } catch (e) {
    stop();
    throw e;
  }
}

class Channel {
  private sequence = 0;
  private pending = new Map<number, { complete: (packet: Packet) => void }>();
  constructor(readonly socket: Socket, private auth?: string) {
    read(socket, 10 * 1024 * 1024, packet => this.pending.get(packet.id)?.complete(packet));
    socket.once("close", () => {
      for (const [id, call] of this.pending) {
        call.complete({ id, error: "Bridge 已断开。操作可能已执行，请重新检查状态。" });
      }
    });
  }
  call<T>(method: string, op?: string, args?: object, signal?: AbortSignal): Promise<T> {
    const id = ++this.sequence;
    signal?.throwIfAborted();
    if (this.socket.destroyed) throw new Error("Bridge 未连接");
    return new Promise((resolve, reject) => {
      const abort = () => this.socket.destroy();
      const timeout = setTimeout(abort, method === "request" ? 35_000 : 8_000);
      signal?.addEventListener("abort", abort, { once: true });
      this.pending.set(id, { complete: packet => {
        clearTimeout(timeout);
        signal?.removeEventListener("abort", abort);
        this.pending.delete(id);
        if (packet.error) reject(new Error(packet.error));
        else resolve(packet.value as T);
      } });
      this.socket.write(JSON.stringify({ id, auth: this.auth, method, op, args }) + "\n");
    });
  }
}

export async function dial(dir: string) {
  const socket = createConnection(pathFor(dir));
  try {
    await once(socket, "connect");
    socket.on("error", () => socket.destroy());
    const auth = windows ? await readFile(join(dir, "bridge.auth"), "utf8") : undefined;
    return new Channel(socket, auth);
  } catch (e) {
    socket.destroy();
    throw e;
  }
}

// One persistent IPC connection per stdio client is the ownership boundary.
// Reconnect only for a new call. Never resend a command on an uncertain result.
export class Remote implements BridgeClient {
  private connecting?: Promise<Channel>;
  private closed = false;
  constructor(private dir: string, private mcp: boolean) {}
  async attach() { await this.connection(); }
  private async connection() {
    if (this.closed) throw new Error("客户端已关闭");
    if (!this.connecting) {
      this.connecting = dial(this.dir).then(async connection => {
        connection.socket.once("close", () => { this.connecting = undefined; });
        if (this.mcp) await connection.call("attach");
        return connection;
      }).catch(() => {
        this.connecting = undefined;
        throw new Error("Bridge 未运行，请启动 adrive start。");
      });
    }
    return this.connecting;
  }
  async status() { return (await this.connection()).call<object>("status"); }
  async invite() { return (await this.connection()).call<{code:string;expiresAt:number}>("invite"); }
  async requestControl() { return (await this.connection()).call<object>("control"); }
  async disconnect() { return (await this.connection()).call<void>("release"); }
  async request(op: string, args: object, signal: AbortSignal) {
    return (await this.connection()).call<Result>("request", op, args, signal);
  }
  close() {
    this.closed = true;
    void this.connecting?.then(c => c.socket.destroy()).catch(() => {});
  }
}
