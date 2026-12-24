# aDrive

授权 Agent 操作 Android 手机。支持截图、读取控件、点击、滑动、输入和打开应用。可按需开启[设备诊断与应用管理](docs/commands.md)。手机端采用 [Miuix](https://github.com/miuix-kotlin-multiplatform/miuix)，可选无障碍、Shizuku 或 Root。

## 下载安装

从 [GitHub Releases](https://github.com/wlyzqm/aDrive/releases/latest) 下载配套的两个文件。升级到 0.3.1 时请同时更新两端。

- **手机** · Android 11 及以上，安装 `aDrive-0.3.1.apk`。
- **电脑** · 安装 Node.js 22 的最新补丁版或更高版本，解压 `aDrive-mcp-0.3.1.zip`。包含 Bridge、MCP 和运行依赖。

## 快速连接

在同一局域网内，将以下内容加入 Codex 的 MCP 配置，替换脚本绝对路径并开启新会话。MCP 自动启动或复用 Bridge，默认无客户端 30 秒后停止。

```toml
[mcp_servers.adrive]
command = "node"
args = ["/path/to/aDrive/mcp/dist/index.js"]
```

1. 手机在「设置」选择操控方式并授权。纯文本模型建议使用无障碍。
2. 对 Agent 说「显示 aDrive 配对二维码」。如果客户端不显示图片，改说「给我可粘贴的 aDrive 配对邀请」。
3. 在「Agent」扫码或粘贴，核对连接信息后点「保存并连接」。邀请 5 分钟内有效，只能使用一次。
4. 手机显示「在线 · 待命」后，告诉 Agent 需要它做什么，在手机上确认操控申请。以后点「开始」的大开关即可重连或断开。

[主动连接与被动连接、EasyTier、常驻部署](docs/usage.md) · [MCP 工具](docs/tools.md) · [开发与构建](docs/development.md) · [文档目录](docs/README.md)

## 许可证

[MITNC-1.0](LICENSE) · 第三方依赖与 Gradle Wrapper 保留各自的许可证。
