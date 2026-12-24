import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import { once } from "node:events";
import { mkdtemp, readFile, rm, stat } from "node:fs/promises";
import { createConnection, createServer } from "node:net";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { createInterface } from "node:readline";
import { test } from "node:test";
import { connect } from "node:tls";
import { Client } from "@modelcontextprotocol/sdk/client/index.js";
import { StdioClientTransport } from "@modelcontextprotocol/sdk/client/stdio.js";
import { Bridge } from "../dist/bridge.js";

const host = "127.0.0.1";

async function fixture(t, mode, options = {}) {
  const dir = await mkdtemp(join(tmpdir(), "adrive-mcp-"));
  t.after(() => rm(dir, { recursive: true, force: true }));
  const args = ["dist/index.js", "--state-dir", dir];
  const code = execFileSync(process.execPath, [...args, "--pairing"], { encoding: "utf8" }).trim();
  assert.match(code, /^[\w-]{22}\.[\w-]{22}$/);
  const [pin, token] = code.split(".");
  const file = join(dir, "identity.json");
  const identity = JSON.parse(await readFile(file, "utf8"));
  const { cert } = identity;
  if (process.platform !== "win32") assert.equal((await stat(file)).mode & 0o777, 0o600);

  const listener = createServer();
  listener.listen(0, host);
  await once(listener, "listening");
  const { port } = listener.address();
  let incoming = once(listener, "connection");
  if (mode === "listen") listener.close();
  else t.after(() => listener.close());

  if (options.local) {
    const bridge = new Bridge({ mode, host, port }, identity, options.limits);
    t.after(() => bridge.stop());
    await bridge.start();
    return { bridge, phone, token };
  }

  const client = new Client({ name: "adrive-test", version: "2" });
  t.after(() => client.close());
  await client.connect(new StdioClientTransport({
    command: process.execPath,
    args: ["dist/index.js", "direct", "--state-dir", dir, "--" + mode, host, "--port", String(port)],
  }));
  const call = (op, args = {}) => client.callTool({ name: "adrive_" + op, arguments: args });
  const status = async () => JSON.parse((await call("status")).content[0].text);

  async function phone() {
    const raw = mode === "connect" ? (await incoming)[0] : createConnection({ host, port });
    if (mode === "connect") incoming = once(listener, "connection");
    const socket = connect({
      socket: raw,
      ca: cert,
      checkServerIdentity: (_, peer) => {
        const digest = createHash("sha256").update(peer.raw).digest().subarray(0, 16);
        assert.equal(digest.toString("base64url"), pin);
      },
    });
    t.after(() => socket.destroy());
    await once(socket, "secureConnect");
    const lines = createInterface({ input: socket })[Symbol.asyncIterator]();
    const send = msg => socket.write(JSON.stringify(msg) + "\n");
    const read = async () => JSON.parse((await lines.next()).value);
    const hello = { type: "hello", version: 2, token, device: "测试机", backend: "accessibility" };
    async function sync() {
      send({ type: "ping" });
      assert.equal((await read()).type, "pong");
    }
    return { socket, send, read, hello, sync };
  }
  return { client, call, status, phone, token };
}

async function requestControl(call, read) {
  const state = JSON.parse((await call("request_control")).content[0].text);
  assert.equal(state.state, "awaiting_confirmation");
  const offer = await read();
  assert.equal(offer.type, "control");
  assert.ok(offer.id);
  return offer.id;
}

test("主动连接，校验身份、手机确认、截图、暂停与恢复、输入及断线撤权", { timeout: 15_000 }, async t => {
  const { client, call, status, phone, token } = await fixture(t, "listen");
  const { tools } = await client.listTools();
  assert.equal(tools.length, 12);
  const launch = tools.find(tool => tool.name === "adrive_launch");
  const command = tools.find(tool => tool.name === "adrive_command");
  assert.match(launch.description, /adrive_inspect/);
  assert.deepEqual(launch.inputSchema.required, ["packageName"]);
  assert.match(command.description, /adrive_launch/);
  assert.match(command.description, /awaiting_root.*盾牌.*granted/);
  assert.equal(command.inputSchema.properties.privilege.default, "shell");
  assert.equal((await status()).mcpVersion, client.getServerVersion().version);
  assert.equal(tools.some(tool => /shell|pause|resume/.test(tool.name)), false);
  const instructions = (await call("pairing", { format: "help" })).content[0].text;
  assert.equal(instructions.includes(token), false);
  assert.ok(instructions.length > 0);
  const qr = await call("pairing");
  assert.equal(qr.content.some(block => block.type === "image"), true);
  assert.equal(JSON.stringify(qr.content).includes(token), false);

  const wrong = await phone();
  const rejected = once(wrong.socket, "close");
  wrong.send({ ...wrong.hello, token: "a".repeat(22) });
  assert.equal((await wrong.read()).type, "error");
  await rejected;
  const legacy = await phone();
  legacy.send({ ...legacy.hello, version: 1 });
  assert.equal((await legacy.read()).type, "error");
  assert.equal((await status()).state, "disconnected");

  // An unverified connection must not block a legitimate hello.
  const idle = await phone();
  const { socket, send, read, hello } = await phone();
  send(hello);
  assert.deepEqual(await read(), { type: "paired", version: 2 });
  idle.send(idle.hello);
  await once(idle.socket, "close");
  assert.equal((await status()).state, "standby");
  assert.equal((await call("screenshot")).isError, true);
  send({ type: "ping" });
  assert.equal((await read()).type, "pong");

  const id = await requestControl(call, read);
  assert.equal((await status()).state, "awaiting_confirmation");
  assert.equal((await call("screenshot")).isError, true);
  send({ type: "ready", id, capabilities: ["screenshot", "tap", "text", "swipe", "key", "launch", "inspect"] });
  send({ type: "ping" });
  assert.equal((await read()).type, "pong");
  const active = await status();
  assert.equal(active.state, "ready");
  assert.equal(active.device, "测试机");
  assert.equal(JSON.stringify(active).includes(token), false);
  assert.equal((await call("tap", { x: -1, y: 0 })).isError, true);
  assert.equal((await call("launch", { packageName: "a.b;id" })).isError, true);

  const args = { width: 540, quality: 80, crop: { x: 20, y: 35, width: 1080, height: 1200 } };
  const shot = call("screenshot", args);
  const request = await read();
  assert.equal(request.type, "request");
  assert.equal(request.op, "screenshot");
  assert.deepEqual(request.args, args);
  const data = { frame: "frame-1", width: 540, height: 600, originX: 20, originY: 35 };
  const image = Buffer.alloc(80_000).toString("base64");
  send({ type: "result", id: request.id, ok: true, data, image });
  assert.deepEqual((await shot).content, [
    { type: "text", text: JSON.stringify(data) }, { type: "image", mimeType: "image/jpeg", data: image },
  ]);

  const tapArgs = { x: 50, y: 250, frame: data.frame, captureAfterMs: 500 };
  const tap = call("tap", tapArgs);
  const click = await read();
  assert.deepEqual(click.args, tapArgs);
  assert.equal((await call("key", { key: "home" })).isError, true);
  // The phone may pause while an operation is still in flight.
  send({ type: "paused" });
  send({ type: "ping" });
  assert.equal((await read()).type, "pong");
  assert.equal((await status()).state, "paused");
  send({ type: "result", id: click.id, ok: true, data: { frame: "discarded" }, image });
  const response = await tap;
  assert.equal(response.isError, true);
  assert.match(response.content[0].text, /已暂停/);
  assert.ok(!response.content.some(block => block.type === "image"));
  assert.equal((await call("screenshot")).isError, true);
  assert.equal((await call("key", { key: "home" })).isError, true);
  send({ type: "resumed" });
  send({ type: "ping" });
  assert.equal((await read()).type, "pong");
  assert.equal((await status()).state, "ready");

  const stale = call("tap", tapArgs);
  const resumed = await read();
  send({ type: "result", id: resumed.id, ok: false, error: "frame 已过期" });
  assert.equal((await stale).content[0].text, "frame 已过期");
  const input = call("text", { text: "手机\n中文" });
  assert.deepEqual((await read()).args, { text: "手机\n中文" });
  socket.destroy();
  assert.equal((await input).isError, true);
  assert.equal((await status()).state, "disconnected");
  assert.equal((await call("key", { key: "home" })).isError, true);
});

test("精简读屏只在 MCP 处理，保留原始模式并按屏幕内可见区域定位", { timeout: 15_000 }, async t => {
  const { call, phone, status } = await fixture(t, "listen");
  const { send, read, hello } = await phone();
  send(hello);
  assert.equal((await read()).type, "paired");
  const id = await requestControl(call, read);
  send({ type: "ready", id, capabilities: ["inspect", "command", "root_command"] });
  send({ type: "ping" });
  assert.equal((await read()).type, "pong");
  // Accessibility must never expose command access, even if a phone advertises it.
  assert.deepEqual((await status()).capabilities, ["inspect"]);
  assert.equal((await call("command", { argv: ["id"] })).isError, true);

  async function inspect(args, data) {
    const pending = call("inspect", args);
    const request = await read();
    assert.equal(request.op, "inspect");
    assert.deepEqual(request.args, {});
    send({ type: "result", id: request.id, ok: true, data });
    const result = await pending;
    assert.equal(result.content.length, 1);
    assert.equal(result.content[0].type, "text");
    return JSON.parse(result.content[0].text);
  }

  const screen = { screenWidth: 1080, screenHeight: 2400 };
  const window = { ...screen, packageName: "com.example.app", truncated: true };
  const data = { ...window, nodes: [
    { text: " 搜索 ", description: "", id: "search", class: "Button", clickable: true, editable: false, bounds: [-50, -40, 80, 31] },
    { description: "输入", editable: true, focused: true, bounds: [1079, 2399, 1100, 2500] },
    { scrollable: true, bounds: [0, 100, 1080, 1800] },
    { text: "屏幕外", bounds: [1080, 0, 1200, 80] },
    { text: "空区域", bounds: [0, 10, 200, 10] },
    { text: "无效", bounds: [0, 0, null, 40] },
    { text: " ", clickable: false, bounds: [1, 1, 20, 20] },
  ] };
  assert.deepEqual(await inspect({}, data), data);
  assert.deepEqual(await inspect({ compact: false }, data), data);
  assert.deepEqual(await inspect({ compact: true }, data), { ...window, nodes: [
    { text: "搜索", id: "search", clickable: true, x: 40, y: 15 },
    { description: "输入", editable: true, focused: true, x: 1079, y: 2399 },
    { scrollable: true, x: 540, y: 950 },
  ] });
  const focusOnly = await inspect({ compact: true }, { ...screen, focus: "mCurrentFocus=App" });
  assert.equal(focusOnly.focus, "mCurrentFocus=App");
  assert.match(focusOnly.hint, /无障碍/);
  assert.equal(focusOnly.nodes, undefined);
});

test("被动连接，Bridge 发起 TCP、结束受控回到待命，掉线后需重新申请", { timeout: 15_000 }, async t => {
  const { call, phone, status } = await fixture(t, "connect");
  const { hello, send, read, socket } = await phone();
  send({ ...hello, backend: "shizuku" });
  assert.equal((await read()).type, "paired");
  const id = await requestControl(call, read);
  send({ type: "ready", id, capabilities: ["key", "launch"] });
  send({ type: "ping" });
  assert.equal((await read()).type, "pong");
  assert.equal((await call("inspect")).isError, true);
  assert.equal((await call("command", { argv: ["id"] })).isError, true);
  // Launch is a screen operation even with Shizuku and device commands disabled.
  const launchArgs = { packageName: "com.example.app", captureAfterMs: 2100 };
  assert.equal((await call("launch", { ...launchArgs, argv: ["id"] })).isError, true);
  const launching = call("launch", launchArgs);
  const app = await read();
  assert.equal(app.op, "launch");
  assert.deepEqual(app.args, launchArgs);
  send({ type: "result", id: app.id, ok: false, error: "未找到桌面入口" });
  const failed = await launching;
  assert.equal(failed.isError, true);
  assert.match(failed.content[0].text, /未找到桌面入口[\s\S]*adrive_inspect/);
  const result = call("key", { key: "back" });
  const request = await read();
  assert.equal(request.op, "key");
  assert.deepEqual(request.args, { key: "back" });
  send({ type: "result", id: request.id, ok: true, data: {} });
  assert.deepEqual((await result).content, [{ type: "text", text: "{}" }]);
  send({ type: "paused" });
  send({ type: "ping" });
  assert.equal((await read()).type, "pong");
  assert.equal((await status()).state, "paused");
  await call("disconnect");
  assert.deepEqual(await read(), { type: "release", id });
  send({ type: "standby", id });
  send({ type: "ping" });
  assert.equal((await read()).type, "pong");
  assert.equal((await status()).state, "standby");
  const id2 = await requestControl(call, read);
  send({ type: "ready", id: id2, capabilities: ["key", "command", "root_command"] });
  send({ type: "ping" });
  assert.equal((await read()).type, "pong");
  assert.equal((await status()).state, "ready");
  assert.deepEqual((await status()).capabilities, ["key", "command"]);
  assert.equal((await call("command", { argv: ["id"], privilege: "root" })).isError, true);
  const argv = ["pm", "list", "packages", "-3"];
  const pending = call("command", { argv });
  const command = await read();
  assert.equal(command.op, "command");
  assert.deepEqual(command.args, { argv, privilege: "shell" });
  send({ type: "result", id: command.id, ok: true, data: { output: "package:com.example.app" } });
  assert.equal(JSON.parse((await pending).content[0].text).output, "package:com.example.app");
  const closed = once(socket, "close");
  socket.destroy();
  await closed;

  // Reopening TCP must not carry over the previous approval.
  const reconnect = await phone();
  reconnect.send(reconnect.hello);
  assert.equal((await reconnect.read()).type, "paired");
  assert.equal((await status()).state, "standby");
  assert.equal((await call("key", { key: "back" })).isError, true);
});

test("命令只接收参数数组，Root 验证期间禁止操作，确认后需显式重发", { timeout: 15_000 }, async t => {
  const { call, phone, status } = await fixture(t, "listen");
  const { send, read, hello, sync } = await phone();
  send({ ...hello, backend: "root" });
  assert.equal((await read()).type, "paired");
  const root = { argv: ["id", "-u"], privilege: "root" };
  const id = await requestControl(call, read);
  assert.equal((await call("command", root)).isError, true);
  send({ type: "ready", id, capabilities: ["command", "root_command", "screenshot", "text"] });
  await sync();
  assert.equal((await status()).rootState, "off");
  for (const argv of ["id", [], [""], ["id -u"], ["id\n"], ["id;"], ["|"], ["中文"], ["x".repeat(256)], Array(13).fill("a")]) {
    assert.equal((await call("command", { argv })).isError, true);
  }
  assert.equal((await call("command", { ...root, privilege: "other" })).isError, true);

  const waiting = { state: "awaiting_root", executed: false };
  const notify = state => send({ type: "root_status", id, state });
  async function invoke(data, beforeReply) {
    const response = call("command", root);
    const request = await read();
    assert.equal(request.op, "command");
    assert.deepEqual(request.args, root);
    beforeReply?.();
    send({ type: "result", id: request.id, ok: true, data });
    assert.deepEqual(JSON.parse((await response).content[0].text), data);
    return request.id;
  }

  // Block immediately even if the asynchronous notification follows the reply.
  const operation = await invoke(waiting);
  assert.equal((await status()).rootState, "pending");
  notify("pending");
  send({ type: "root_status", id: operation, state: "granted" });
  notify("invalid");
  await sync();
  assert.equal((await status()).rootState, "pending");
  assert.equal((await call("screenshot")).isError, true);
  assert.equal((await call("text", { text: "test" })).isError, true);
  assert.equal((await call("command", { argv: ["id"] })).isError, true);
  assert.equal((await call("command", root)).isError, true);
  notify("granted");
  await sync(); // No automatic replay on approval.
  assert.equal((await status()).rootState, "granted");
  await invoke({ executed: true, output: "0" });
  notify("off");
  await sync();
  assert.equal((await status()).rootState, "off");
  await invoke(waiting, () => { notify("pending"); notify("denied"); });
  assert.equal((await status()).rootState, "denied");
  assert.equal((await call("command", root)).isError, true);
  await sync();
});

test("Root 状态仅当前控制者可见，暂停或等待验证仍可释放，旧通知不影响下一次受控", { timeout: 15_000 }, async t => {
  const { bridge, phone } = await fixture(t, "listen", { local: true });
  const first = bridge.client(), second = bridge.client();
  const { send, read, hello, sync } = await phone();
  send({ ...hello, backend: "root" });
  assert.equal((await read()).type, "paired");
  const request = (client, op, args) => client.request(op, args, new AbortController().signal);
  const capabilities = ["command", "root_command", "root_status"];
  await first.requestControl();
  const { id } = await read();
  send({ type: "ready", id, capabilities });
  await sync();
  await assert.rejects(request(first, "root_command", {}), /不支持/);
  await assert.rejects(request(first, "root_status", { state: "granted" }), /不支持/);
  await assert.rejects(request(first, "command", { argv: ["id"], script: "id" }));
  const command = request(first, "command", { argv: ["id", "-u"], privilege: "root" });
  const operation = await read();
  send({ type: "root_status", id, state: "pending" });
  send({ type: "result", id: operation.id, ok: true, data: { state: "awaiting_root", executed: false } });
  await command;
  send({ type: "paused" });
  await sync();
  assert.equal((await first.status()).rootState, "pending");
  assert.equal((await second.status()).rootState, undefined);
  await assert.rejects(second.disconnect(), /其他客户端/);
  await first.disconnect();
  assert.deepEqual(await read(), { type: "release", id });
  assert.equal((await first.status()).rootState, undefined);
  send({ type: "standby", id });
  await sync();
  await second.requestControl();
  const next = await read();
  send({ type: "ready", id: next.id, capabilities });
  send({ type: "root_status", id, state: "granted" });
  await sync();
  assert.equal((await second.status()).rootState, "off");
  send({ type: "standby", id: next.id });
  await sync();
  await second.requestControl();
  const limited = await read();
  send({ type: "ready", id: limited.id, capabilities: ["command"] });
  send({ type: "root_status", id: limited.id, state: "granted" });
  await sync();
  assert.equal((await second.status()).rootState, undefined);
  await assert.rejects(request(second, "command", { argv: ["id"], privilege: "root" }), /Root/);
});

test("共享一个连接时只有申请者可以操作或释放，旧确认和延迟结果不会跨会话生效", { timeout: 15_000 }, async t => {
  const { bridge, phone } = await fixture(t, "listen", { local: true });
  const first = bridge.client();
  const second = bridge.client();
  const { send, read, hello, sync } = await phone();
  const inspect = client => client.request("inspect", {}, new AbortController().signal);
  send(hello);
  assert.equal((await read()).type, "paired");
  assert.equal((await first.requestControl()).state, "awaiting_confirmation");
  const original = await read();
  assert.equal((await second.requestControl()).state, "busy");
  await assert.rejects(second.disconnect(), /其他客户端/);
  send({ type: "standby", id: original.id });
  await sync();
  assert.equal((await second.status()).state, "standby");

  await second.requestControl();
  const current = await read();
  assert.notEqual(current.id, original.id);
  send({ type: "ready", id: original.id, capabilities: ["inspect"] });
  await sync();
  assert.equal((await second.status()).state, "awaiting_confirmation");
  await assert.rejects(inspect(second), /授权/);
  send({ type: "ready", id: current.id, capabilities: ["inspect"] });
  await sync();
  await assert.rejects(inspect(first), /其他客户端/);
  send({ type: "paused" });
  await sync();
  assert.equal((await second.status()).state, "paused");
  assert.equal((await first.status()).state, "busy");
  await assert.rejects(first.disconnect(), /其他客户端/);
  send({ type: "resumed" });
  await sync();

  const pending = assert.rejects(inspect(second), /已释放/);
  const old = await read();
  second.close();
  assert.deepEqual(await read(), { type: "release", id: current.id });
  await pending;
  await assert.rejects(second.requestControl(), /已关闭/);
  assert.equal((await first.requestControl()).state, "busy");
  send({ type: "standby", id: current.id });
  await sync();
  await first.requestControl();
  const next = await read();
  send({ type: "ready", id: next.id, capabilities: ["inspect"] });
  await sync();
  const latest = inspect(first);
  const request = await read();
  send({ type: "result", id: old.id, ok: true, data: { stale: true } });
  send({ type: "result", id: request.id, ok: true, data: { current: true } });
  assert.deepEqual(await latest, { ok: true, data: { current: true } });
});

test("等待确认和空闲受控均有期限，状态查询与心跳不续期", { timeout: 15_000 }, async t => {
  const limits = { approval: 250, idle: 250, release: 3000, operation: 3000 };
  const { bridge, phone } = await fixture(t, "listen", { local: true, limits });
  const client = bridge.client();
  const { send, read, hello, sync } = await phone();
  send(hello);
  assert.equal((await read()).type, "paired");
  for (const approved of [false, true]) {
    await client.requestControl();
    const { id } = await read();
    if (approved) send({ type: "ready", id, capabilities: ["tap"] });
    await sync();
    assert.equal((await client.status()).state, approved ? "ready" : "awaiting_confirmation");
    assert.deepEqual(await read(), { type: "release", id });
    assert.equal((await client.status()).state, "releasing");
    send({ type: "standby", id });
    await sync();
    assert.equal((await client.status()).state, "standby");
  }
});

test("临时邀请在过期、重发或首次兑换后失效，长期配对可复用", { timeout: 15_000 }, async t => {
  const { bridge, phone, token } = await fixture(t, "listen", { local: true });
  const client = bridge.client();
  const invite = async () => {
    const { code, expiresAt } = await client.invite();
    assert.ok(expiresAt > Date.now() && expiresAt <= Date.now() + 300_000);
    assert.equal(code.includes(token), false);
    return { token: code.split(".")[1], expiresAt };
  };
  const redeem = async credential => {
    const connection = await phone();
    connection.send({ ...connection.hello, token: credential });
    const reply = await connection.read();
    const closed = once(connection.socket, "close");
    connection.socket.destroy();
    await closed;
    // Wait for the remote TLS close callback before dialing again.
    for (let n = 0; n < 100 && (await client.status()).state !== "disconnected"; n++) {
      await new Promise(resolve => setTimeout(resolve, 5));
    }
    assert.equal((await client.status()).state, "disconnected");
    return reply;
  };
  const expired = await invite();
  const clock = t.mock.method(Date, "now", () => expired.expiresAt + 1);
  assert.equal((await redeem(expired.token)).type, "error");
  clock.mock.restore();
  const old = await invite();
  const fresh = await invite();
  assert.equal((await redeem(old.token)).type, "error");
  const issued = await redeem(fresh.token);
  assert.deepEqual(issued, { type: "paired", version: 2, token });
  assert.equal((await redeem(fresh.token)).type, "error");
  assert.deepEqual(await redeem(issued.token), { type: "paired", version: 2 });
});
