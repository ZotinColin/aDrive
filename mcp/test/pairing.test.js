import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { createHash } from "node:crypto";
import { mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import jsQR from "jsqr";

function decodeTerminalQr(output) {
  const rows = output.trimEnd().split("\n").map(line => {
    assert.ok(line.startsWith("\x1b[0;30;107m") && line.endsWith("\x1b[0m"));
    return line.slice("\x1b[0;30;107m".length, -4);
  });
  const columns = rows[0].length;
  assert.ok(rows.length <= 24 && columns <= 80);
  const scale = 8;
  const width = columns * scale;
  const height = rows.length * 2 * scale;
  const pixels = new Uint8ClampedArray(width * height * 4).fill(255);
  for (let y = 0; y < rows.length * 2; ++y) {
    const row = rows[Math.floor(y / 2)];
    assert.equal(row.length, columns);
    for (let x = 0; x < columns; ++x) {
      if (!(y % 2 ? "▄█" : "▀█").includes(row[x])) continue;
      assert.ok(y >= 4 && y < rows.length * 2 - 4 && x >= 4 && x < columns - 4);
      for (let dy = 0; dy < scale; ++dy) {
        for (let dx = 0; dx < scale; ++dx) {
          const pos = ((y * scale + dy) * width + x * scale + dx) * 4;
          pixels.fill(0, pos, pos + 3);
        }
      }
    }
  }
  return jsQR(pixels, width, height)?.data;
}

test("扫码与复制共用同一持久配对码，复制失败或重定向时不泄漏密钥", async t => {
  const dir = await mkdtemp(join(tmpdir(), "adrive-pair-"));
  t.after(() => rm(dir, { recursive: true, force: true }));
  function run(flags, env = {}) {
    return spawnSync(process.execPath, ["dist/index.js", "--state-dir", dir, ...flags], {
      encoding: "utf8", env: { ...process.env, ...env },
    });
  }

  const original = run(["--pairing"]);
  assert.equal(original.status, 0);
  const code = original.stdout.trim();
  assert.ok(/^[\w-]{22}\.[\w-]{22}$/.test(code));
  const qr = run(["--qr"]);
  assert.equal(qr.status, 0);
  assert.ok(decodeTerminalQr(qr.stdout) === code);
  const noDisclosure = result => {
    const logs = result.stdout + result.stderr;
    assert.ok(!logs.includes(code.split(".")[1]));
    assert.ok(!logs.includes(Buffer.from(code).toString("base64")));
  };
  noDisclosure(qr);

  const redirected = run(["--copy"], { SSH_TTY: "/dev/pts/99" });
  assert.equal(redirected.status, 1);
  assert.match(redirected.stderr, /--qr/);
  noDisclosure(redirected);
  const conflict = run(["--copy", "--pairing"]);
  assert.equal(conflict.status, 1);
  noDisclosure(conflict);

  if (process.platform === "linux") {
    // Simulate a clipboard owner. Never modify the host's clipboard during tests.
    const env = { SSH_TTY: "", SSH_CONNECTION: "", WAYLAND_DISPLAY: "test", DISPLAY: "", PATH: dir };
    const missing = run(["--copy"], env);
    assert.equal(missing.status, 1);
    assert.match(missing.stderr, /--qr/);
    noDisclosure(missing);
    const digest = createHash("sha256").update(code).digest("hex");
    await writeFile(join(dir, "wl-copy"), `#!${process.execPath}
const input = require("node:fs").readFileSync(0);
const digest = require("node:crypto").createHash("sha256").update(input).digest("hex");
if (process.argv.length !== 2 || digest !== "${digest}") process.exit(1);
`, { mode: 0o700 });
    const copy = run(["--copy"], env);
    assert.equal(copy.status, 0);
    noDisclosure(copy);
  }
});
