import { spawnSync } from "node:child_process";
import qrcode from "qrcode-generator";

// Two rows of modules per character keep the entire code on an 80×24 terminal.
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
  const failed = new Error("无法访问剪贴板，请改用 --qr 在终端显示配对二维码。");
  if (SSH_TTY || SSH_CONNECTION) {
    // Never emit OSC 52 into a redirected stream. Terminals can silently decline it.
    if (!process.stdout.isTTY || TERM === "dumb") throw failed;
    process.stdout.write(`\x1b]52;c;${Buffer.from(code).toString("base64")}\x07`);
    return "已向本地终端发送复制请求。若终端不支持 OSC 52，请改用 --qr。";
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
