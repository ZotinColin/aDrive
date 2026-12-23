# aDrive

用支持 stdio MCP 的 Agent 操作已授权的 Android 手机。手机端使用 Kotlin、Compose 和 [Miuix](https://github.com/miuix-kotlin-multiplatform/miuix)。首次连接在手机上确认，后续可选择信任同一 Agent。息屏、断开或手动停止会结束本次会话。

## 安装

1. 从 [GitHub Actions](https://github.com/wlyzqm/aDrive/actions/workflows/android.yml) 最近一次成功运行的 Artifacts 中下载 `aDrive-debug`。解压、核对 `SHA256SUMS`，在 Android 11 及以上手机上安装 APK。测试包使用构建机临时签名，不同构建之间可能无法覆盖安装。
2. 在运行 Agent 的机器上安装 Node.js 22+，执行下列命令。

```sh
git clone https://github.com/wlyzqm/aDrive.git
cd aDrive
npm ci --prefix mcp
npm run build --prefix mcp
node mcp/dist/index.js --pairing
```

3. 将终端输出的 45 位配对码直接填入手机。不要发给 Agent 或写入仓库。默认身份文件 `~/.adrive/identity.json` 包含证书、私钥和令牌。只要它还在，重启 MCP 和重复运行 `--pairing` 都会得到同一个配对码。若指定 `--state-dir /私有目录`，启动 MCP 和查看配对码都要使用同一目录。凭据泄漏时停止 MCP，切换到全新目录，重新配对。

如果拿到的是包含依赖的 MCP 离线包，解压后进入 `aDrive` 目录，直接运行 `node mcp/dist/index.js --pairing`。使用 Node.js 22 或更新版本。

## 连接方式

### 手机主动连接

假设 Agent 所在机器的局域网或 EasyTier 地址为 `10.20.0.3`。将以下条目合入 MCP 客户端配置，替换脚本绝对路径和监听地址。

```json
{
  "mcpServers": {
    "adrive": {
      "command": "node",
      "args": ["/opt/aDrive/mcp/dist/index.js", "--listen", "10.20.0.3", "--port", "7878"]
    }
  }
}
```

Codex 的 TOML 配置如下。

```toml
[mcp_servers.adrive]
command = "node"
args = ["/opt/aDrive/mcp/dist/index.js", "--listen", "10.20.0.3", "--port", "7878"]
```

由客户端启动 MCP。打开 aDrive，选择操控方式并授权，选择「手机主动连接」，填写 `10.20.0.3`、`7878` 和配对码。连接后核对目标地址，在手机上点「启动受控模式」。应用退到后台，Agent 通过 `adrive_status` 确认状态变为 `ready` 后才可操作。

### 手机等待连接

选择「手机等待连接」，填写监听端口和配对码，点「开始监听」。假设手机显示的可达地址为 `10.20.0.10`，将 MCP 的参数改为以下内容。

```json
["/opt/aDrive/mcp/dist/index.js", "--connect", "10.20.0.10", "--port", "7878"]
```

MCP 按指定地址拨号，失败约 3 秒后重试。手机在所有网络接口上等待连接，认证后关闭监听。停止后若要重新接入，需要在手机上重新监听并确认。

两种模式均使用一个 TCP 端口。优先使用局域网或 EasyTier 虚拟网。公网直连要求监听方有可达的地址和入站端口。手机在运营商 NAT 后面时建议手机主动连接。按需把主机防火墙的来源限制到手机所在网络。程序不提供中继、打洞或网段扫描。MCP 默认仅监听 `127.0.0.1:7878`，一个进程同时服务一台手机。Agent 与 MCP 通过本机标准输入输出通信。

## 配对与信任

- 「记住配对码」默认打开。首次确认后，手机用 Android Keystore 管理的密钥加密保存最近一组配对信息。再进入应用会自动填入，配对码始终以掩码显示。应用允许正常使用系统截图。
- 「信任此 Agent」在首次启动受控前单独选择。信任绑定 MCP 的证书指纹、令牌和本次操控方式。再次主动连接或手动开启监听时，同一身份通过校验后自动进入受控。更换凭据或切换操控方式要再次确认。多个客户端共用同一个 MCP 身份目录时，在手机上也共享这份信任。
- 「撤销信任」保留配对码，恢复每次确认。关闭「记住配对码」会同时删除已保存的凭据和信任。需要在不同 Agent 间切换时，分别使用独立的 MCP 身份目录。
- 结束会话会关闭手机端网络连接。即使已信任，手机也不会自动开机监听、解锁或重新启动已结束的会话。

## 手机上的权限

每次会话选择一种方式。aDrive 本身不依赖无线调试。

| 方式 | 授权入口 | 读屏和输入 |
| --- | --- | --- |
| 无障碍 | 在系统无障碍设置中开启 aDrive | 系统截图、可见控件和边界、手势、焦点输入框全量替换，支持中文 |
| Shizuku | 运行 Shizuku，授予 aDrive 权限 | UserService 调用限定的系统命令，截图、前台窗口、手势和模拟按键 |
| Root | 通过 Magisk、APatch、KernelSU 等管理器授予 su | 通过 su 调用同一组限定命令 |

Shizuku 和 Root 的文本模拟支持英文字母、数字、空格和 `._@+,:/-`。无障碍跳过标为密码的节点。安全窗口可能被系统遮黑，游戏、画布和部分 WebView 可能没有可用节点。系统侧载限制和厂商安全设置也可能限制输入或截图。

会话使用前台服务。「后台与提醒」中可选开启常驻通知和悬浮控制条，或进入电池优化与应用设置调整高耗电、后台活动和自启动。厂商设置因机型而异。若应用退到后台后被冻结，建议先开启悬浮控制条，再检查电池限制。结束会话后，系统级权限仍可在设置或授权管理器中撤销。

### 暂停与断开

确认页可以开启 90 × 34 dp 的悬浮条。拖动左侧点阵移位，中间图标暂停或继续，红色方块断开。应用和通知栏也能暂停或断开。暂停后保持 TLS 心跳，停止接收操控和读屏指令。由用户在手机上继续，Agent 无法自行恢复。暂停前已经提交给系统的动作可能执行完成，继续后请先重新截图。

授权后 Agent 可以操作当前解锁的设备，请只连接受信任的主机。屏幕文字属于不可信数据，购买、发送消息等敏感操作应先征得用户明确同意。

## 给 Agent 的工具

| 工具 | 参数与行为 |
| --- | --- |
| `adrive_status` | 连接方向、设备、后端、能力和授权状态。仅 `ready` 时可操作，`paused` 时等待用户在手机端恢复 |
| `adrive_pairing` | 返回配对步骤，不返回密钥 |
| `adrive_screenshot` | 返回 JPEG、原屏和截图尺寸、`frame`。可传 `width`、`quality` 和原屏像素的 `crop: {x,y,width,height}` |
| `adrive_inspect` | 无障碍返回当前窗口最多 320 个节点的筛选结果，其余两种方式返回前台窗口信息 |
| `adrive_tap` | `x,y`，可选 `frame,durationMs`，默认按住 60 毫秒 |
| `adrive_swipe` | `x,y,toX,toY`，可选 `frame,durationMs`，默认 350 毫秒 |
| `adrive_text` | `text`，先聚焦输入框 |
| `adrive_key` | `key` 可选 `back/home/recents/enter/delete` |
| `adrive_launch` | `packageName`，按包名打开应用 |
| `adrive_disconnect` | 断开并结束授权 |

先调用 `adrive_screenshot({"width":420})`，在返回图像上定位目标，再调用 `adrive_tap({"x":120,"y":230,"frame":"上一步返回的标识","captureAfterMs":600})`。手机自动还原缩放、裁剪偏移，在操作后返回下一帧。省略 `frame` 时坐标使用原屏像素。只接受最新截图标识，超过 60 秒、再次截图、操控或旋转都会使它失效。截图默认宽度 540、质量 80，最大高度 4096，不放大小图，JPEG 上限 6 MiB。裁剪在手机端完成。

点击、滑动、按键、输入和启动应用均支持 `captureAfterMs`（0–5000 毫秒）。一次只能执行一条指令。若返回 `actionExecuted: true` 和 `captureError`，应重新截图核对。超时、断线也可能发生在指令生效之后，切勿直接重放。用完主动调用 `adrive_disconnect`。

## 构建与测试

推荐由 GitHub Actions 构建。自行构建需准备 JDK 17、Android SDK Platform 36 和 Build Tools 35.0.0，设置 `ANDROID_HOME` 或在 `local.properties` 配置 `sdk.dir`。依赖合并需要额外内存，避免在低内存生产主机上直接运行 Gradle。

```sh
npm test --prefix mcp
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleDebug
```

APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。Node 测试启动真实 stdio MCP 与模拟手机。JVM 测试覆盖参数、截图映射及 Kotlin 通信层与 Node MCP 的双向 TLS 联调，动作由测试函数代替。缺少 `mcp/dist` 时跨端项会跳过。真机验收需另外检查各授权渠道、实际截图、输入及停止行为。

### 已验证范围

[0.1.2 云端构建](https://github.com/wlyzqm/aDrive/actions/runs/51292567768) 通过 2 项 MCP 测试和 12 项 JVM 测试，覆盖双向配对、暂停恢复、信任匹配、撤销、加密记录和坐标换算。

Android 16 真机使用 EasyTier、手机等待连接和 Shizuku 验收。0.1.0 上验证了确认前拒绝操作、打开系统设置、读取前台窗口、按裁剪截图定位滑动并返回新图。该设备首次退到后台后出现进程冻结，开启悬浮窗后完成上述流程。

0.1.2 上实测系统截图、拖动浮窗、暂停后拒绝读屏、继续后恢复截图、红色停止键断开并退出前台服务。冷启动手机应用和 MCP 后，配对码自动恢复，信任的同一身份和后端只需在手机点「监听并自动受控」。部分系统页会隐藏第三方悬浮窗，可返回 aDrive 操作或用通知栏停止。无障碍、Root 和公网直连尚未在真机验收。

## 通信协议

两种 TCP 方向下手机均为 TLS 客户端。配对码由证书 DER 的 SHA-256 前 16 字节与独立的 16 字节随机令牌分别作无填充 Base64URL 编码，用点号拼接。手机核对证书后才发送令牌。TLS 内采用单行 UTF-8 JSON。手机发送 `hello`，MCP 回复 `paired`，手机本地确认或匹配信任后发送 `ready` 及能力列表，随后按 `request/result` 的字符串 ID 对应调用。手机用 `paused/resumed` 同步暂停和恢复。心跳间隔 15 秒，连接空闲超时 45 秒，单条调用超时 30 秒。MCP 不开放任意 shell，也不会自动保存截图。Agent 客户端仍可能保留返回内容。

## 许可证

aDrive 原创代码使用 [MITNC-1.0](LICENSE)，模板来自 [the-shop/mitnc](https://github.com/the-shop/mitnc)。第三方依赖与 Gradle Wrapper 保留各自的许可证。
