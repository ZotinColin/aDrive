# 手机与主机使用指南

从 [Releases](https://github.com/wlyzqm/aDrive/releases/latest) 下载同一版本的 APK 和 MCP 压缩包。在 Android 11 及以上手机安装 APK，在运行 Agent 的电脑上安装 Node.js 22 或更高版本，解压 MCP 到固定位置。压缩包已含运行依赖，无需安装 ADB。

## 网络与 MCP 配置

Agent 加载 stdio MCP 时会自动启动或复用本机 Bridge。同一局域网内可直接配置 MCP。首次启动时 Bridge 优先选择一个内网 IPv4 地址，找不到时仅监听本机。

在 Codex 的 `~/.codex/config.toml` 加入以下配置。将路径换成解压后的绝对路径，Windows 可写成 `C:/Tools/aDrive/mcp/dist/index.js`。

```toml
[mcp_servers.adrive]
command = "node"
args = ["/path/to/aDrive/mcp/dist/index.js", "mcp"]
```

支持 `mcpServers` 的客户端可合并以下配置。

```json
{
  "mcpServers": {
    "adrive": {
      "command": "node",
      "args": ["/path/to/aDrive/mcp/dist/index.js", "mcp"]
    }
  }
}
```

重启客户端，打开新会话。让 Agent 检查 `adrive_status`，首次配对前显示 `disconnected` 属于正常情况。

### 指定地址与连接方向

有多张网卡、使用 EasyTier 或需要切换方向时，选一行追加到 MCP 的 `args`，把示例 IP 换成实际地址。先退出旧客户端并等待 Bridge 停止，再加载新配置。

| 手机模式 | 追加到 MCP 的参数 | 需要允许入站的一端 |
| --- | --- | --- |
| 主动连接 | `"--listen", "192.168.1.20"` | 电脑在自己的地址上监听，手机连电脑 |
| 被动连接 | `"--connect", "192.168.1.30"` | 手机监听，电脑反复尝试连接该手机地址 |

默认端口为 TCP 7878。可加 `"--port", "8787"` 更换端口，或加 `"--name", "书房电脑"` 指定配对时的默认名称。成功启动后会记住配置。切换方向后也要在手机上编辑对应连接。

优先使用局域网或 EasyTier 虚拟网地址。公网直连时，监听端须有可达的端口，建议限制入站来源。若电脑在路由器后，配置端口转发，用 `--listen` 指定电脑本机地址，用 `--advertise` 指定手机能访问的公网地址或域名。外部端口不同时，在手机「高级设置」修改端口。aDrive 不提供中继或打洞。

### 后台管理

手动管理时，在解压后的 `aDrive` 目录执行命令。Windows PowerShell 将 `./adrive` 换成 `.\adrive.cmd`。

最后一个 MCP 客户端退出时立即释放控制权。默认再等 30 秒，期间新客户端可复用 Bridge。若一直没有客户端，Bridge 自动停止。下次启动时，仍在等待的手机会自动重连。

- 调整等待时间可在 MCP 配置的 `"mcp"` 后追加 `"--idle-seconds", "120"`。可设 1–86400 秒，设为 `0` 则常驻。多个客户端共享时，以启动 Bridge 的第一个客户端配置为准。
- `./adrive start` 手动启动常驻 Bridge。单独运行 `./adrive pair` 启动的 Bridge 在无客户端 300 秒后停止。`./adrive status` 查看状态和地址，`./adrive stop` 停止进程并断开手机。
- Linux 需要 systemd 托管时，先停止普通后台进程，再运行 `./adrive install`。可附加上表的地址参数。普通用户默认登录时启动，root 安装为开机启动的系统服务。
- 用户服务用 `systemctl --user restart adrive-bridge` 重启，用 `systemctl --user disable --now adrive-bridge` 停用。系统服务去掉 `--user`。修改服务参数或移动安装目录后，重新执行 `./adrive install`。仅允许连接已启动的服务时，在 MCP 的 `"mcp"` 参数后追加 `"--no-start"`。

主机命令与 MCP 应使用同一系统账户。默认目录 `~/.adrive` 保存身份文件 `identity.json` 和网络配置 `endpoint.json`。共用身份的客户端也共享手机信任。需要隔离时，为每组命令和对应 MCP 配置指定独立的 `--state-dir` 目录和可用端口。

## 设置与权限

在手机「设置」选择一种操控方式，所有 Agent 共用。首次连接时如缺少授权，按提示完成授权并返回 aDrive。

| 方式 | 如何授权 | 读屏与输入 |
| --- | --- | --- |
| 无障碍 | 在系统无障碍设置中启用 aDrive | 可截图、读取可见控件和边界。输入会替换焦点输入框的全部内容，支持中文 |
| Shizuku | 先启动 Shizuku，再授权 aDrive | 可截图、读取前台窗口、模拟手势和按键 |
| Root | 在 Magisk、APatch、KernelSU 等管理器中授予 su 权限 | 与 Shizuku 使用同一组限定命令 |

纯文本模型建议选无障碍，让 Agent 用 `adrive_inspect` 并传入 `compact=true`，每次操作后重新读取控件。密码节点、游戏画布和部分 WebView 可能没有可读文字。Shizuku 和 Root 输入支持英文字母、数字、空格及 `._@+,:/-`。

建议允许通知，以便在后台收到操控申请。按需开启悬浮控制条，受控时可以随时暂停或断开。

## 添加 Agent

1. 在会话中说「请显示 aDrive 配对二维码」。Agent 调用 `adrive_pairing` 后，在手机「Agent」点「扫码配对」。若客户端无法显示图片，让 Agent 用 `format=text` 获取邀请，复制完整 JSON 到手机，点「粘贴配对码」。
2. 核对预填的主机信息，可修改连接名称。在「高级设置」可查看方向、地址和端口。点「保存并连接」，配对成功后手机保存长期凭据。只用一次可关闭「保存此连接」，点「临时连接」。
3. 手机显示绿色「在线 · 待命」后即可向 Agent 下达任务。以后点「开始」大开关即可重连上次保存的目标。要换目标，先断开，再到「Agent」点对应记录的「连接」。

也可在电脑运行 `./adrive pair` 显示二维码，`./adrive pair --copy` 复制邀请，或 `./adrive pair --text` 显示完整文本。邀请仅可使用一次，5 分钟内有效，重新生成会使上一份失效。请勿转发或公开。

## 确认、暂停和断开

Agent 看到 `standby` 后调用 `adrive_request_control`。手机收到申请时，在应用内或点通知核对对端和操控方式，点「允许操控」。取消或 60 秒内未确认会回到待命。Agent 应通过 `adrive_status` 确认状态为 `ready` 后再[读屏或操作](tools.md)。

- 红色表示受控中。通过「Agent」、通知或悬浮条暂停，橙色表示已暂停。只有手机端可以继续，已提交的动作可能执行完成。
- 任务完成后让 Agent 调用 `adrive_disconnect` 释放控制权，手机回到待命。持有控制权的 MCP 退出或 5 分钟无操作也会释放。
- 蓝色呼吸表示正在等待或重连，无需反复点开关。在「开始」点开关可停止等待或彻底断开，息屏也会断开。

## 管理信任

保存连接后，可在操控申请中开启「信任此 Agent」。以后手机连接到该身份时，新的操控申请会自动获准。临时连接不继承信任。

断开后，在「Agent」点连接名称可编辑连接。「取消自动受控」恢复逐次确认，保留配对和系统权限。「删除连接」清除手机上的这条记录和信任。撤销 Shizuku、Root 或无障碍权限请到相应管理器或系统设置操作。

## 升级与排错

- **从 0.1.x 升级**。先退出旧 MCP，保留主机身份目录与原有 `--listen` 或 `--connect` 参数，更新 APK 和电脑端文件，重启客户端。同签名覆盖安装可沿用已有配对。旧版纯配对码仍可导入，需手动核对地址和方向。旧版 `--qr`、`--copy`、`--pairing` 及手机记录里的「复制配对码」提供长期凭据，请勿发到会话中。
- **一直在等待**。用 `./adrive status` 核对方向、地址和端口。检查两端网络、监听端防火墙和端口转发。切到后台才断开时，在手机「设置」检查电池优化、自启动和后台活动限制。
- **配对失败**。检查两端系统时间和版本，获取最新邀请。若 Bridge 与 MCP 版本不一致，重启 Bridge 和客户端。
- **状态为 busy**。另一个客户端正在操控，请让它释放控制权。网络中断后，先重新检查状态和屏幕，再决定是否重做上一步。
