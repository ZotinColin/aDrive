# 开发与构建

## 环境和测试

使用 Node.js 22 或更高版本、JDK 17、Android SDK Platform 36 和 Build Tools 35.0.0。设置 `ANDROID_HOME` 或在仓库根目录的 `local.properties` 中配置 `sdk.dir`。在仓库根目录依次执行以下命令。

```sh
npm ci --prefix mcp
npm test --prefix mcp
./gradlew --no-daemon :app:testDebugUnitTest :app:assembleRelease
```

`npm test` 会先编译 TypeScript，再测试两种连接方向、控制权互斥、一次性邀请、超时释放、设备命令和 Root 验证状态。`mcp/test/daemon.test.js` 会启动独立 Bridge 和多个 stdio 客户端，实际解码 MCP 返回的二维码并检查服务退出。CI 在 Ubuntu 和 Windows 上运行这项测试。

仅编译 MCP 可用 `npm run build --prefix mcp`。缺少 `mcp/dist/index.js` 时，Android JVM 测试会跳过 Kotlin 与 Node 的联调，CI 会检查跳过项。

## 进程与代码入口

每个 Agent 加载 `adrive mcp` 时通过本机 IPC 复用同一身份目录的 Bridge，缺席时自动启动。`--no-start` 可禁止自动启动。最后一个客户端退出时立即释放控制权，默认无客户端 30 秒后停止 Bridge，期间再次接入可复用。`mcp --idle-seconds` 可设 1–86400 秒或 0（常驻），以启动 Bridge 的首个客户端配置为准。

`adrive start` 启动常驻后台进程，`adrive pair` 单独启动的进程在无客户端 300 秒后退出。`adrive bridge` 前台运行，Linux 可选 `adrive install` 交由 systemd 托管。`direct` 供测试在同一进程运行 MCP 和 Bridge。

Bridge 独立维护手机连接，只有 stdio 进程加载 MCP SDK。默认身份目录为 `~/.adrive`，测试用 `--state-dir` 指定临时目录。Unix 使用私有目录中的套接字，Windows 使用命名管道和每次启动生成的凭据。每条 IPC 连接对应一个独立客户端。

| 模块 | 职责 |
| --- | --- |
| `mcp/src/index.ts`、`config.ts`、`ipc.ts` | 命令行、配置、服务启停与本机通信 |
| `identity.ts`、`pairing.ts`、`pairing-tool.ts` | 持久身份、邀请、二维码和剪贴板 |
| `tools.ts`、`bridge.ts` | MCP 工具与参数、TLS 会话、控制权与请求调度 |
| `MainActivity.kt`、`StartPanel.kt`、`AgentPanel.kt`、`DeviceSettings.kt`、`About.kt` | Compose 与 Miuix 界面 |
| `PairingOffer.kt`、`PairStore.kt` | 邀请解析、连接记录和信任 |
| `SessionService.kt`、`PhoneLink.kt`、`ControlBar.kt` | Android 前台服务、连接、受控状态和悬浮控制条 |
| `RootApproval.kt`、`control/CommandAccess.kt` | 手机端身份验证和本次受控的命令权限 |
| `control/DeviceCommands.kt`、`control/DeviceRunner.kt` | 设备命令清单、执行身份、超时和输出限制 |
| `control/` | 控件读取、特权命令、截图和坐标映射 |

Android 代码位于 `app/src/main/java/io/github/wlyzqm/adrive/`。新增操作时同步更新工具参数、手机端能力列表、参数校验和测试。Shizuku 和 Root 仅接受限定命令。

## 手机通信协议 v2

主动连接时，手机拨号，Bridge 以 `--listen` 监听。被动连接时，手机监听，Bridge 以 `--connect` 拨号。两种方向下手机都是 TLS 客户端，Bridge 提供证书。TLS 内每行一条 UTF-8 JSON 消息。

1. **邀请**。二维码和文本邀请包含 `v: 2`、`name`、`mode`、`host`、`port`、`expiresAt`（毫秒时间戳）和 `code`。主动连接使用 `active` 和手机可达的主机地址，被动连接使用 `passive` 和空地址。`code` 将证书 DER 的 SHA-256 前 16 字节与 16 字节随机令牌分别按无填充 Base64URL 编码，用点号连接。临时令牌仅保存在 Bridge 内存中，5 分钟过期，重新签发会使旧邀请失效。
2. **待命**。手机校验证书指纹后发送 `hello`，携带 `version: 2`、`token`、`device`、`backend`。Bridge 验证后回复 `paired` 和 `version: 2`。首次兑换邀请时，Bridge 消耗临时令牌并在回复中附上长期 `token`。使用长期令牌重连时直接进入待命。
3. **申请**。Bridge 为申请者独占控制权，发送带唯一 `id` 的 `control`。手机确认或按信任设置自动批准后，以相同 `id` 回复 `ready` 和 `capabilities`，拒绝则回复 `standby`。申请限时 60 秒。
4. **操作**。仅允许已获批的客户端串行操作。每条 `request` 有独立的 `id`、`op` 和 `args`。手机以相同操作 `id` 回复 `result`，成功时包含 `ok: true`、`data` 和可选的 Base64 JPEG 字段 `image`，失败时包含 `ok: false` 与 `error`。手机以 `paused`、`resumed` 通知暂停和恢复。暂停后停止下发操作，丢弃在途操作的结果。
5. **释放**。客户端主动释放或退出、申请超时、受控空闲 5 分钟或操作超时 30 秒时，Bridge 发送带申请 `id` 的 `release`。手机回复同一 `id` 的 `standby` 后才可再次申请。5 秒内未收到回复则断开连接。

手机每 15 秒发送 `ping`，Bridge 回复 `pong`，心跳超时为 45 秒。网络中断会清除本次授权，重连后回到待命，不重放操作。

### 设备命令扩展

0.3.0 沿用协议 v2。手机启用设备命令后，Shizuku 在 `ready.capabilities` 中声明 `command`，Root 另声明 `root_command`。后者仅表示支持申请。两种权限都通过 `op: "command"` 发送，参数为 `argv` 和 `privilege`。MCP 与 Bridge 共用参数校验，手机按[命令清单](commands.md)匹配完整参数组合，并在执行前核验身份。

每次受控独立创建 `CommandAccess`。首次 Root 请求返回 `{"state":"awaiting_root","executed":false}`，手机只保留供用户核对的命令文本。手机通过 `root_status` 回报验证结果，`id` 对应 `control.id`，与操作的 `request.id` 分开。Bridge 忽略其他受控会话的通知。验证期间两端禁止远程操作，60 秒未完成则拒绝。验证通过后需重新发起命令。

维护操作由 `ControlEngine` 核验目标是否为可维护的第三方应用。普通命令要求 UID 2000，高级命令要求 UID 0。`DeviceRunner` 合并标准输出和错误输出，最多保留 32 KiB，执行限时 15 秒。

## 启动应用与授权窗

`launch` 独立于设备命令。对 Shizuku 和 Root，手机按包名查找 MAIN/LAUNCHER 入口，不要求入口声明 DEFAULT。优先显式启动同包、已启用且已导出的入口，未解析时才按包名启动。每次请求只发起一次启动，失败时仅返回归类后的原因和退出码。

盾牌和通知指向同一个私有透明授权窗。该窗口独立于主界面，按受控会话和申请标识核验状态。系统验证期间原应用可能短暂失焦。模拟器测试使用独立测试 APK，验证无 DEFAULT 类别的应用能启动，并以模拟申请检查盾牌、拒绝与返回原画面。系统生物验证和真实 Root 命令仍需真机验收。

## 验收与发布

[构建工作流](../.github/workflows/android.yml) 按变更范围在 Android 14 模拟器上用临时签名副本测试启动、页签和空态跳转，截图保存到 `aDrive-ui`。真机另验两种连接方向、扫码与粘贴、断网重连、信任与撤销、三种操控方式和悬浮条。确认待命和暂停时不能读屏，恢复后旧截图坐标失效，息屏或停止后连接关闭。

发布前同步 Android 的 `versionName`、`versionCode`，以及 MCP 的 `package.json`、锁文件和 `src/config.ts` 版本。在 `docs/releases/` 添加对应版本说明。CI 的 `aDrive-distribution` 构件包含以下文件。

- `aDrive-unsigned.apk` 来自 `app/build/outputs/apk/release/app-release-unsigned.apk`，已检查对齐。用发布密钥签名为 `aDrive-0.3.1.apk`，再用 `apksigner verify` 验证。
- `aDrive-mcp-0.3.1.zip` 包含 `adrive`、`adrive.cmd`、编译结果、生产依赖、文档和许可证。
- `SHA256SUMS` 发布前按顺序用签名后的 APK 和 MCP 压缩包重新生成。

[发布工作流](../.github/workflows/release.yml) 由临时分支 `release-upload/v<版本号>` 触发。从已验证的 main 提交派生，仅增加一次提交，在 `distribution/` 放入两个发布包和新校验文件。工作流核对主分支、证书指纹、版本和校验值，将标签和 Release 指向源代码提交。发布后核对下载文件并清理临时分支。发布密钥、主机身份和配对凭据均不得提交或打包。
