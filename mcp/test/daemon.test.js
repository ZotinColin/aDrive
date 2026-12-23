import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { once } from "node:events";
import { mkdtemp, rm } from "node:fs/promises";
import { createServer } from "node:net";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import { inflateSync } from "node:zlib";
import { Client } from "@modelcontextprotocol/sdk/client/index.js";
import { StdioClientTransport } from "@modelcontextprotocol/sdk/client/stdio.js";
import jsQR from "jsqr";

// Read the single grayscale IDAT emitted by pngQr, then scan the actual MCP image.
function scan(image) {
  assert.equal(image.mimeType, "image/png");
  const png = Buffer.from(image.data, "base64");
  assert.equal(png.subarray(0, 8).toString("hex"), "89504e470d0a1a0a");
  const width = png.readUInt32BE(16), height = png.readUInt32BE(20);
  assert.equal(png.readUInt16BE(24), 0x0800);
  assert.equal(png.toString("ascii", 37, 41), "IDAT");
  const pixels = inflateSync(png.subarray(41, 41 + png.readUInt32BE(33)));
  const rgba = new Uint8ClampedArray(width * height * 4).fill(255);
  for (let y = 0, i = 0, j = 0; y < height; y++) {
    assert.equal(pixels[i++], 0);
    for (let x = 0; x < width; x++, j += 4) rgba[j] = rgba[j + 1] = rgba[j + 2] = pixels[i++];
  }
  const qr = jsQR(rgba, width, height);
  assert.ok(qr, "MCP pairing QR must be scannable");
  return JSON.parse(qr.data);
}

const host = "127.0.0.1";
async function freePort(port = 0) {
  const server = createServer().listen(port, host);
  await once(server, "listening");
  const bound = server.address().port;
  server.close();
  await once(server, "close");
  return bound;
}

test("two stdio agents share one Bridge and receive short-lived QR and text invitations", { timeout: 45_000 }, async t => {
  const dir = await mkdtemp(join(tmpdir(), "adrive shared-"));
  const args = ["dist/index.js", "--state-dir", dir];
  const cli = (...options) => execFileSync(process.execPath, [...args, ...options],
    { encoding: "utf8", windowsHide: true, timeout: 16_000 }).trim();
  const clients = [1, 2].map(i => new Client({ name: "test-" + i, version: "2" }));
  let pid, stopped = false;
  t.after(async () => {
    await Promise.allSettled(clients.map(client => client.close()));
    try {
      if (!stopped) cli("stop");
    } catch (error) {
      if (pid) process.kill(pid);
      throw error;
    } finally {
      await rm(dir, { recursive: true, force: true, maxRetries: 3 });
    }
  });

  const name = "测试 主机", port = await freePort();
  const [pin, token] = cli("--pairing").split(".");
  pid = JSON.parse(cli("start", "--listen", host, "--port", String(port), "--name", name)).pid;
  assert.ok(Number.isSafeInteger(pid) && pid > 0);
  assert.equal(JSON.parse(cli("status")).pid, pid, "Bridge must survive launcher exit");
  const call = async (client, tool, params = {}) =>
    (await client.callTool({ name: "adrive_" + tool, arguments: params })).content;
  const status = async client => JSON.parse((await call(client, "status"))[0].text);
  for (const client of clients) {
    await client.connect(new StdioClientTransport({ command: process.execPath, args: [...args, "mcp", "--no-start"] }));
    assert.equal((await status(client)).pid, pid);
  }

  const check = ticket => {
    const { code, expiresAt, ...fields } = ticket;
    assert.deepEqual(fields, { v: 2, name, mode: "active", host, port });
    assert.ok(code.startsWith(pin + ".") && !code.includes(token));
    assert.match(code.split(".")[1], /^[\w-]{22}$/);
    assert.ok(expiresAt > Date.now() + 270_000 && expiresAt <= Date.now() + 300_000);
    return code;
  };
  const [first, second] = clients;
  const qr = await call(first, "pairing");
  const code = check(scan(qr.find(item => item.type === "image")));
  assert.ok(qr.filter(item => item.type === "text").every(item => !item.text.includes(pin) && !item.text.includes(token)));
  await first.close();
  assert.equal((await status(second)).pid, pid);
  const text = await call(second, "pairing", { format: "text" });
  assert.notEqual(check(JSON.parse(text[0].text)), code);
  await second.close();
  assert.equal(JSON.parse(cli("status")).pid, pid);
  cli("stop");
  assert.equal(JSON.parse(cli("status")).state, "stopped");
  await freePort(port);
  stopped = true;
});

test("auto-started Bridge idles only after the last stdio agent leaves", { timeout: 45_000 }, async t => {
  const { setTimeout: sleep } = await import("node:timers/promises");
  const dir = await mkdtemp(join(tmpdir(), "adrive idle-"));
  const args = ["dist/index.js", "--state-dir", dir];
  const cli = command => JSON.parse(execFileSync(process.execPath, [...args, command],
    { encoding: "utf8", windowsHide: true, timeout: 10_000 }));
  const clients = [];
  async function attach(...options) {
    const client = new Client({ name: "idle-" + clients.length, version: "2" });
    clients.push(client);
    await client.connect(new StdioClientTransport({ command: process.execPath, args: [...args, "mcp", ...options] }));
    return client;
  }
  t.after(async () => {
    await Promise.allSettled(clients.map(client => client.close()));
    try { cli("stop"); }
    finally { await rm(dir, { recursive: true, force: true, maxRetries: 3 }); }
  });

  // Neither client calls a tool. Registration must happen during stdio startup.
  const port = await freePort();
  const first = await attach("--idle-seconds", "3", "--listen", host, "--port", String(port));
  const { pid, idleSeconds, clients: count } = cli("status");
  assert.ok(Number.isSafeInteger(pid) && pid > 0);
  assert.equal(idleSeconds, 3);
  assert.equal(count, 1);
  function check(expected) {
    const status = cli("status");
    assert.equal(status.pid, pid);
    assert.equal(status.clients, expected);
  }
  const second = await attach("--no-start");
  check(2);
  await first.close();
  await sleep(3400);
  check(1);

  await second.close();
  check(0);
  const returning = await attach("--no-start");
  check(1);
  await sleep(3400);
  check(1);
  await returning.close();

  // A status probe midway through the grace period must not restart the clock.
  await sleep(1400);
  check(0);
  await sleep(2100);
  assert.equal(cli("status").state, "stopped");
  await freePort(port);
});
