import { spawn } from "node:child_process";
import { homedir } from "node:os";
import { join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { parseArgs } from "node:util";
import type { BridgeClient } from "./bridge.js";
import { configuration, explicit, saveConfig, version, type Config, type Options } from "./config.js";
import { dial, hostIpc, prepareDir, Remote } from "./ipc.js";

const help = `aDrive ${version} · Node.js 22+
adrive start [--listen HOST | --connect PHONE] [--port 7878] [--name NAME]  手动常驻
adrive pair [--copy | --text]       显示或复制一次性邀请
adrive install                      Linux systemd 常驻服务
adrive status | stop                本机 Bridge 状态或停止
adrive mcp [--no-start] [--idle-seconds 30]   默认随 MCP 启停，0 为常驻
adrive bridge                       前台运行 Bridge，适合系统服务
公共参数 --state-dir DIR（默认 ~/.adrive）、--advertise HOST（扫码所用地址）
手机主动连接对应 --listen，手机被动连接对应 --connect。更改参数前先停止旧 Bridge。
旧版 --qr、--copy、--pairing 仅供本机查看长期凭据，请勿发到会话中。`;

async function startBridge(dir: string, config: Config, save: boolean) {
  const { Bridge } = await import("./bridge.js");
  const { loadIdentity } = await import("./identity.js");
  const bridge = new Bridge(config, await loadIdentity(dir));
  try {
    await bridge.start();
    if (save) await saveConfig(dir, config);
    return bridge;
  } catch (e) {
    bridge.stop();
    throw e;
  }
}

async function spawnBridge(dir: string, config: Config, idleSeconds: number) {
  const args = ["--max-old-space-size=96", "--max-semi-space-size=2", fileURLToPath(import.meta.url),
    "bridge", "--idle-seconds", String(idleSeconds), "--state-dir", dir,
    "--" + config.mode, config.host, "--port", String(config.port), "--name", config.name];
  if (config.advertise) args.push("--advertise", config.advertise);
  // Wait for actual bind success. No terminal window, inherited stdio, or pid polling.
  const child = spawn(process.execPath, args, {
    // Detach on Windows too, so the launcher exiting does not terminate its job.
    windowsHide: true, detached: true, stdio: ["ignore", "ignore", "ignore", "ipc"],
  });
  try {
    await new Promise<void>((ok, fail) => {
      const timer = setTimeout(() => { child.kill(); fail(new Error("启动 Bridge 超时")); }, 12_000);
      child.once("message", (message: { error?: string }) => {
        clearTimeout(timer);
        if (message.error) fail(new Error(message.error)); else ok();
      });
      child.once("exit", () => { clearTimeout(timer); fail(new Error("Bridge 启动失败")); });
      child.once("error", error => { clearTimeout(timer); fail(error); });
    });
  } finally {
    if (child.connected) child.disconnect();
    child.unref();
  }
}

async function ensure(dir: string, options: Options, autoStart: boolean, idleSeconds: number) {
  const config = await configuration(dir, options);
  const probe = async () => {
    const channel = await dial(dir);
    try { return await channel.call<Config & {version: string; idleSeconds: number}>("status"); }
    finally { channel.socket.destroy(); }
  };
  let running;
  try { running = await probe(); }
  catch (e) {
    if (!autoStart) throw new Error("Bridge 未运行，请先启动系统服务。");
    try { await spawnBridge(dir, config, idleSeconds); }
    catch (error) {
      // Another Agent may have started the shared process concurrently.
      running = await probe().catch(() => { throw error; });
    }
    running ??= await probe();
  }
  if (running.version !== version) throw new Error("Bridge 和 MCP 版本不一致，请重启 Bridge。");
  if (explicit(options) && (Object.keys(config) as (keyof Config)[]).some(k => config[k] !== running[k])) {
    throw new Error("此身份目录已有不同配置的 Bridge。请先运行 adrive stop 或使用另一 --state-dir。");
  }
  return running;
}

async function stdio(client: BridgeClient, stop?: () => void) {
  const { StdioServerTransport } = await import("@modelcontextprotocol/sdk/server/stdio.js");
  const { createMcpServer } = await import("./tools.js");
  const server = createMcpServer(client);
  server.server.onclose = () => { client.close(); stop?.(); };
  const close = () => void server.close();
  process.stdin.once("end", close);
  process.once("SIGTERM", close);
  process.once("SIGINT", close);
  await server.connect(new StdioServerTransport());
}

async function main() {
  const { values, positionals } = parseArgs({
    allowPositionals: true,
    options: {
      listen: { type: "string" }, connect: { type: "string" }, port: { type: "string" },
      name: { type: "string" }, advertise: { type: "string" },
      "state-dir": { type: "string", default: join(homedir(), ".adrive") },
      "idle-seconds": { type: "string" },
      "no-start": { type: "boolean" }, text: { type: "boolean" },
      pairing: { type: "boolean" }, qr: { type: "boolean" }, copy: { type: "boolean" },
      help: { type: "boolean", short: "h" },
    },
  });
  if (values.help) return console.log(help);
  const command = positionals[0] ?? "mcp";
  const dir = resolve(values["state-dir"]);
  const idleSeconds = Number(values["idle-seconds"] ?? (command === "mcp" ? 30 : command === "pair" ? 300 : 0));
  if (!Number.isInteger(idleSeconds) || idleSeconds < 0 || idleSeconds > 86400 ||
      (values["idle-seconds"] !== undefined && command !== "mcp" && command !== "bridge")) {
    throw new Error("--idle-seconds 适用于 mcp 和 bridge，范围为 0–86400 秒。");
  }
  if (positionals.length > 1 || !["bridge", "mcp", "direct", "pair", "start", "install", "stop", "status"].includes(command)) {
    throw new Error(help);
  }
  if ([values.pairing, values.qr, values.copy, values.text].filter(Boolean).length > 1) {
    throw new Error("--qr、--copy、--text 和 --pairing 只能选择一项。");
  }
  if (!positionals.length && (values.pairing || values.qr || values.copy)) {
    const { loadIdentity, pairingCode } = await import("./identity.js");
    const { copyPairingCode, terminalQr } = await import("./pairing.js");
    const code = pairingCode(await loadIdentity(dir));
    return console.log(values.qr ? terminalQr(code) : values.copy ? copyPairingCode(code) : code);
  }
  if (command !== "direct") await prepareDir(dir);
  if (command === "install") {
    const { install } = await import("./linux.js");
    return install(dir, await configuration(dir, values));
  }
  if (command === "bridge") {
    const config = await configuration(dir, values);
    await hostIpc(dir, () => startBridge(dir, config, true), idleSeconds);
    process.send?.({ ready: true });
    return;
  }
  if (command === "direct") {
    const bridge = await startBridge(dir, await configuration(dir, values), false);
    return stdio(bridge.client(), () => bridge.stop());
  }
  if (command === "stop" || command === "status") {
    const channel = await dial(dir).catch(() => null);
    if (!channel) return console.log(JSON.stringify({ state: "stopped" }));
    try { console.log(JSON.stringify(await channel.call(command) ?? { state: "stopped" })); }
    finally { channel.socket.destroy(); }
    return;
  }
  const status = await ensure(dir, values, !values["no-start"], idleSeconds);
  if (command === "start") {
    if (status.idleSeconds) {
      const channel = await dial(dir);
      try { await channel.call("persist"); }
      finally { channel.socket.destroy(); }
    }
    return console.log(JSON.stringify({ ...status, idleSeconds: 0 }));
  }
  const client = new Remote(dir, command === "mcp");
  if (command === "pair") {
    try {
      const { invitation, copyPairingCode, terminalQr } = await import("./pairing.js");
      const text = await invitation(client);
      console.log(values.text ? text : values.copy ? copyPairingCode(text) : terminalQr(text));
    } finally { client.close(); }
    return;
  }
  // Keep a lease even when the Agent has not issued its first tool call yet.
  await client.attach();
  try { return await stdio(client); }
  catch (e) { client.close(); throw e; }
}

main().catch(error => {
  const message = error instanceof Error ? error.message : "aDrive 启动失败";
  if (process.send) process.send({ error: message });
  else console.error(message);
  process.exitCode = 1;
});
