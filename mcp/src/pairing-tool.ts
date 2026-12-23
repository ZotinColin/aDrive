import type { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { z } from "zod";
import type { BridgeClient } from "./bridge.js";
import { invitation, pngQr } from "./pairing.js";

export function registerPairingTool(server: McpServer, client: BridgeClient) {
  server.registerTool("adrive_pairing", {
    description: "仅在用户要求配对时签发 5 分钟有效、仅可使用一次的邀请。默认把二维码直接展示在当前会话，无法展示图片可选 text，把完整 JSON 原样交给用户粘贴。重新生成会使旧邀请失效。请勿转发或记录。",
    inputSchema: z.strictObject({ format: z.enum(["qr", "text", "help"]).optional() }),
    annotations: { readOnlyHint: false, destructiveHint: false },
  }, async ({ format }) => {
    if (format === "help") return { content: [{ type: "text", text:
      "在手机「Agent」扫码或粘贴完整邀请。也可在主机使用 adrive pair 或 adrive pair --copy。连接后先待命，需操作时再调用 adrive_request_control。" }] };
    const ticket = await invitation(client);
    if (format === "text") return { content: [{ type: "text", text: ticket }] };
    return { content: [
      { type: "text", text: "打开 aDrive → Agent → 扫码配对，确认后连接。二维码仅可使用一次，5 分钟内有效。" },
      { type: "image", mimeType: "image/png", data: pngQr(ticket).toString("base64") },
    ] };
  });
}
