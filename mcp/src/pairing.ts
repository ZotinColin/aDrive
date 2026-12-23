import { crc32, deflateSync } from "node:zlib";
import type { BridgeClient } from "./bridge.js";
import type { Config } from "./config.js";
import { spawnSync } from "node:child_process";
import qrcode from "qrcode-generator";

// Use half blocks to print two rows of modules per terminal row.
export function terminalQr(code: string): string {
  const qr = qrcode(0, "Q");
  qr.addData(code, "Byte");
  qr.make();
  const size = qr.getModuleCount();
  const dark = (row: number, col: number) =>
    row >= 0 && col >= 0 && row < size && col < size && qr.isDark(row, col);
  const lines: string[] = [];
  const margin = 4;
  for (let y = -margin; y < size + margin; y += 2) {
    let line = "\x1b[0;30;107m"; // Black on white, including the quiet zone.
    for (let x = -margin; x < size + margin; ++x) {
      const top = dark(y, x);
      const bottom = dark(y + 1, x);
      line += top ? (bottom ? "█" : "▀") : (bottom ? "▄" : " ");
    }
    lines.push(line + "\x1b[0m");
  }
  return lines.join("\n");
}

export function copyPairingCode(code: string): string {
  const { SSH_TTY, SSH_CONNECTION, TERM, WAYLAND_DISPLAY, DISPLAY } = process.env;
  const fallback = code.startsWith("{") ? "adrive pair" : "adrive --qr";
  const failed = new Error(`无法访问剪贴板，请改用 ${fallback} 在终端显示配对二维码。`);
  if (SSH_TTY || SSH_CONNECTION) {
    // Never emit OSC 52 into a redirected stream. Terminals can silently decline it.
    if (!process.stdout.isTTY || TERM === "dumb") throw failed;
    process.stdout.write(`\x1b]52;c;${Buffer.from(code).toString("base64")}\x07`);
    return `已向本地终端发送复制请求。若终端不支持 OSC 52，请改用 ${fallback}。`;
  }

  const copy = (program: string, ...args: string[]) => {
    const result = spawnSync(program, args, {
      input: code, shell: false, windowsHide: true, timeout: 3000,
      stdio: ["pipe", "ignore", "ignore"],
    });
    return !result.error && result.status === 0;
  };
  const copied =
    (process.platform === "win32" && copy("clip.exe")) ||
    (process.platform === "darwin" && copy("/usr/bin/pbcopy")) ||
    (process.platform === "linux" && (
      (WAYLAND_DISPLAY && copy("wl-copy")) ||
      (DISPLAY && (copy("xclip", "-selection", "clipboard", "-in") || copy("xsel", "--clipboard", "--input")))
    ));
  if (!copied) throw failed;
  return "配对码已复制。";
}

export async function invitation(client: BridgeClient) {
  const status = await client.status() as Config;
  const passive = status.mode === "connect";
  const { code, expiresAt } = await client.invite();
  // Escape non-ASCII to keep the QR payload identical across terminal fonts and scanners.
  return JSON.stringify({
    v: 2, code, name: status.name ?? "aDrive", mode: passive ? "passive" : "active",
    host: passive ? "" : status.advertise || status.host, port: status.port, expiresAt,
  }).replace(/[^\x00-\x7F]/g, ch => "\\u" + ch.charCodeAt(0).toString(16).padStart(4, "0"));
}

// Encode grayscale scanlines in memory so MCP clients get a standard PNG.
// Pairing material never needs a temp file, a shell or a separate window.
export function pngQr(text: string) {
  const qr = qrcode(0, "M");
  qr.addData(text, "Byte");
  qr.make();
  const count = qr.getModuleCount();
  const scale = 8;
  const size = (count + 8) * scale;
  const header = Buffer.alloc(13);
  header.writeUInt32BE(size, 0);
  header.writeUInt32BE(size, 4);
  header[8] = 8;
  const pixels = Buffer.alloc(size * (size + 1), 255);
  for (let y = 0; y < size; y++) {
    const offset = y * (size + 1);
    pixels[offset] = 0;
    const row = Math.floor(y / scale) - 4;
    if (row < 0 || row >= count) continue;
    for (let col = 0; col < count; col++) {
      if (!qr.isDark(row, col)) continue;
      const start = offset + 1 + (4 + col) * scale;
      pixels.fill(0, start, start + scale);
    }
  }
  function chunk(name: string, data: Buffer) {
    const bytes = Buffer.alloc(12 + data.length);
    bytes.writeUInt32BE(data.length);
    bytes.write(name, 4);
    data.copy(bytes, 8);
    bytes.writeUInt32BE(crc32(bytes.subarray(4, -4)), bytes.length - 4);
    return bytes;
  }
  return Buffer.concat([Buffer.from("89504e470d0a1a0a", "hex"), chunk("IHDR", header),
    chunk("IDAT", deflateSync(pixels)), chunk("IEND", Buffer.alloc(0))]);
}
