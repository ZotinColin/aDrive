# aDrive

让支持 stdio MCP 的 Agent 在你授权后操作 Android 手机。支持截图、读取控件、点击、滑动、输入和打开应用。手机端采用 [Miuix](https://github.com/miuix-kotlin-multiplatform/miuix)，可选无障碍、Shizuku 或 Root。

## 下载安装

从 [GitHub Releases](https://github.com/wlyzqm/aDrive/releases/latest) 下载 0.1.3 的两个文件。

- **手机** · 在 Android 11 及以上设备安装 `aDrive-0.1.3.apk`。从调试版首次切换到正式版需先卸载旧版，手机端保存的配对和信任会一并清除。
- **Agent 主机** · 安装 Node.js 22 或更高版本，解压 `aDrive-mcp-0.1.3.zip`，进入 `aDrive` 目录。压缩包已含运行依赖。

## 快速连接

以手机主动连接 Codex 为例。将以下内容加入 MCP 配置，把脚本路径和 `192.168.1.20` 换成实际绝对路径及手机可达的主机地址，再启动客户端。

```toml
[mcp_servers.adrive]
command = "node"
args = ["/path/to/aDrive/mcp/dist/index.js", "--listen", "192.168.1.20", "--port", "7878"]
```

1. 在主机的 `aDrive` 目录运行 `node mcp/dist/index.js --qr`。请勿分享二维码或配对码。
2. 手机在「首页」选择操控方式并授权，到「Agent」点「扫码配对」，扫码后点「保存并使用」。
3. 在「连接」选择「手机主动连接」，填入同一地址和端口，点「连接」。核对对端后点「启动受控模式」。
4. 让 Agent 调用 `adrive_status`，状态为 `ready` 即可操作。手机端可以随时暂停或断开，息屏会结束会话。

## 文档

[使用指南](docs/usage.md) · [MCP 工具](docs/tools.md) · [开发与构建](docs/development.md) · [文档目录](docs/README.md)

## 许可证

[MITNC-1.0](LICENSE) · 第三方依赖与 Gradle Wrapper 保留各自的许可证。
