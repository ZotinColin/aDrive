import { homedir } from "node:os";
import { join } from "node:path";
import { parseArgs } from "node:util";
import { StdioServerTransport } from "@modelcontextprotocol/sdk/server/stdio.js";
import { Bridge } from "./bridge.js";
import { loadIdentity, pairingCode } from "./identity.js";
import { copyPairingCode, terminalQr } from "./pairing.js";
import { createMcpServer } from "./tools.js";

async function main() {
  const { values } = parseArgs({
    options: {
      listen: { type: "string" },
      connect: { type: "string" },
      port: { type: "string", default: "7878" },
      "state-dir": { type: "string", default: join(homedir(), ".adrive") },
      pairing: { type: "boolean" },
      qr: { type: "boolean" },
      copy: { type: "boolean" },
      help: { type: "boolean" },
    },
  });
  if (values.help) {
    console.log("node dist/index.js [--listen HOST | --connect HOST] [--port 7878] [--state-dir DIR]");
    console.log("node dist/index.js (--qr | --copy | --pairing) [--state-dir DIR]");
    console.log("--qr 显示配对二维码，--copy 复制配对码，--pairing 打印配对码。");
    return;
  }
  if ([values.pairing, values.qr, values.copy].filter(Boolean).length > 1) {
    throw new Error("--qr、--copy 和 --pairing 只能选择一项。");
  }
  if (values.listen !== undefined && values.connect !== undefined) {
    throw new Error("Specify either --listen or --connect.");
  }
  const host = values.connect ?? values.listen ?? "127.0.0.1";
  const port = Number(values.port);
  if (!host.trim() || !Number.isInteger(port) || port < 1 || port > 65535) {
    throw new Error("Expected a host and a port from 1 to 65535.");
  }
  const identity = await loadIdentity(values["state-dir"]);
  if (values.pairing || values.qr || values.copy) {
    const code = pairingCode(identity);
    console.log(values.qr ? terminalQr(code) : values.copy ? copyPairingCode(code) : code);
    return;
  }

  const bridge = new Bridge({ mode: values.connect ? "connect" : "listen", host, port }, identity);
  await bridge.start();
  const server = createMcpServer(bridge);
  server.server.onclose = () => bridge.stop();
  const stop = () => void server.close();
  process.stdin.once("end", stop);
  process.once("SIGTERM", stop);
  process.once("SIGINT", stop);
  await server.connect(new StdioServerTransport());
}

main().catch(error => {
  console.error(error.message);
  process.exit(1);
});
