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

const host = "127.0.0.1";

async function fixture(t, mode) {
  const dir = await mkdtemp(join(tmpdir(), "adrive-mcp-"));
  t.after(() => rm(dir, { recursive: true, force: true }));
  const args = ["dist/index.js", "--state-dir", dir];
  const code = execFileSync(process.execPath, [...args, "--pairing"], { encoding: "utf8" }).trim();
  assert.match(code, /^[\w-]{22}\.[\w-]{22}$/);
  const [pin, token] = code.split(".");
  const file = join(dir, "identity.json");
  const { cert } = JSON.parse(await readFile(file, "utf8"));
  if (process.platform !== "win32") assert.equal((await stat(file)).mode & 0o777, 0o600);

  const listener = createServer();
  listener.listen(0, host);
  await once(listener, "listening");
  const { port } = listener.address();
  let incoming = once(listener, "connection");
  if (mode === "listen") listener.close();
  else t.after(() => listener.close());

  const client = new Client({ name: "adrive-test", version: "1" });
  t.after(() => client.close());
  await client.connect(new StdioClientTransport({
    command: process.execPath,
    args: [...args, "--" + mode, host, "--port", String(port)],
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
    const hello = { type: "hello", version: 1, token, device: "测试机", backend: "accessibility" };
    return { socket, send, read, hello };
  }
  return { client, call, status, phone, token };
}

test("手机主动连接，校验身份、手机确认、截图、暂停与恢复、输入及断线撤权", { timeout: 15_000 }, async t => {
  const { client, call, status, phone, token } = await fixture(t, "listen");
  const { tools } = await client.listTools();
  assert.equal(tools.length, 10);
  assert.equal(tools.some(tool => /shell|pause|resume/.test(tool.name)), false);
  const instructions = (await call("pairing")).content[0].text;
  assert.equal(instructions.includes(token), false);
  assert.match(instructions, /--qr/);
  assert.match(instructions, /--copy/);

  const wrong = await phone();
  wrong.send({ ...wrong.hello, token: "a".repeat(22) });
  await once(wrong.socket, "close");
  assert.equal((await status()).state, "disconnected");

  // An unverified connection must not block a legitimate hello.
  const idle = await phone();
  const { socket, send, read, hello } = await phone();
  send(hello);
  assert.deepEqual(await read(), { type: "paired" });
  idle.send(idle.hello);
  await once(idle.socket, "close");
  assert.equal((await status()).state, "awaiting_confirmation");
  assert.equal((await call("screenshot")).isError, true);
  send({ type: "ping" });
  assert.equal((await read()).type, "pong");

  send({ type: "ready", capabilities: ["screenshot", "tap", "text", "swipe", "key", "launch", "inspect"] });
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
  send({ type: "result", id: click.id, ok: false, error: "frame 已过期" });
  const response = await tap;
  assert.equal(response.isError, true);
  assert.equal(response.content[0].text, "frame 已过期");
  assert.equal((await call("screenshot")).isError, true);
  assert.equal((await call("key", { key: "home" })).isError, true);
  send({ type: "resumed" });
  send({ type: "ping" });
  assert.equal((await read()).type, "pong");
  assert.equal((await status()).state, "ready");

  const input = call("text", { text: "手机\n中文" });
  assert.deepEqual((await read()).args, { text: "手机\n中文" });
  socket.destroy();
  assert.equal((await input).isError, true);
  assert.equal((await status()).state, "disconnected");
  assert.equal((await call("key", { key: "home" })).isError, true);
});

test("手机被动监听，MCP 发起 TCP、提供 TLS 证书并主动断开", { timeout: 15_000 }, async t => {
  const { call, phone, status } = await fixture(t, "connect");
  const { hello, send, read, socket } = await phone();
  send({ ...hello, backend: "shizuku" });
  assert.equal((await read()).type, "paired");
  send({ type: "ready", capabilities: ["key"] });
  send({ type: "ping" });
  assert.equal((await read()).type, "pong");
  assert.equal((await call("inspect")).isError, true);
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
  const closed = once(socket, "close");
  await call("disconnect");
  await closed;
  assert.equal((await status()).state, "disconnected");

  // Reopening TCP must not carry over the previous approval.
  const reconnect = await phone();
  reconnect.send(reconnect.hello);
  assert.equal((await reconnect.read()).type, "paired");
  assert.equal((await status()).state, "awaiting_confirmation");
  assert.equal((await call("key", { key: "back" })).isError, true);
});
