# 开发与构建

## 环境和命令

使用 Node.js 22 或更高版本、JDK 17、Android SDK Platform 36、Build Tools 35.0.0。设置 `ANDROID_HOME` 或在仓库根目录的 `local.properties` 中配置 `sdk.dir`。在仓库根目录按顺序执行以下命令。

```sh
npm ci --prefix mcp
npm test --prefix mcp
./gradlew --no-daemon :app:testDebugUnitTest :app:assembleRelease
```

`npm test` 先编译 TypeScript，再启动真实 stdio MCP 与模拟手机联调。仅需编译时可用 `npm run build --prefix mcp`。JVM 测试覆盖参数校验、截图坐标、配对记录、信任和 Kotlin 与 Node 的通信。缺少 `mcp/dist/index.js` 会跳过跨端测试，CI 检查跳过项。

## 构建与发布

[GitHub Actions 工作流](https://github.com/wlyzqm/aDrive/blob/main/.github/workflows/android.yml) 运行上述测试，生成 `aDrive-distribution` 构件。

- Android 的 Release 构建输出为 `app/build/outputs/apk/release/app-release-unsigned.apk`。CI 检查对齐并以 `aDrive-unsigned.apk` 归档。发布时在本地用发布密钥签名，用 Android Build Tools 的 `apksigner verify` 验证签名，再命名为 `aDrive-0.1.4.apk`。发布校验值需按签名后的文件重新计算。
- MCP 发布包 `aDrive-mcp-0.1.4.zip` 包含文档、许可证、编译结果、依赖清单和生产依赖。解压后入口为 `aDrive/mcp/dist/index.js`。在 `aDrive` 目录可用 `node mcp/dist/index.js --help` 检查入口。

发布前同步 Android 的 `versionName` 和 `versionCode`，以及 MCP 的 `package.json`、锁文件和服务版本。发布密钥、主机身份文件和配对码均不得提交到仓库或打入分发包。

[发布工作流](https://github.com/wlyzqm/aDrive/blob/main/.github/workflows/release.yml) 由临时分支 `release-upload/v<版本号>` 触发。分支从已验证的 main 提交派生，只增加一次提交，在 `distribution/` 放入正式签名的 APK、MCP 压缩包和按此顺序生成的 `SHA256SUMS`。工作流核对主分支、证书指纹、版本、文件校验值后，将版本标签和 Release 指向源代码提交。发布后核对下载文件并清理该临时分支。

## 代码入口

| 模块 | 职责 |
| --- | --- |
| `mcp/src/index.ts`、`identity.ts`、`pairing.ts` | 命令行、持久身份、二维码及剪贴板 |
| `mcp/src/tools.ts`、`bridge.ts` | MCP 工具与参数、TLS 会话和请求调度 |
| `MainActivity.kt`、`StartPanel.kt`、`AgentPanel.kt`、`DeviceSettings.kt`、`About.kt`、`PairStore.kt` | Compose 与 Miuix 界面、配对记录和信任 |
| `SessionService.kt`、`PhoneLink.kt`、`ControlBar.kt` | Android 前台服务、连接状态和悬浮控制条 |
| `control/` | 控件读取、特权命令、截图和坐标映射 |

Android 代码位于 `app/src/main/java/io/github/wlyzqm/adrive/`。新增操作时同步更新工具参数、手机端能力列表、参数校验及对应测试。Shizuku 和 Root 仅接受限定命令，不提供任意 shell 接口。

## 通信协议 v1

两种 TCP 连接方向下，手机始终是 TLS 客户端，MCP 始终提供服务器证书。配对码将证书 DER 的 SHA-256 前 16 字节和独立的 16 字节随机令牌分别按无填充 Base64URL 编码，再用点号拼接。二维码直接编码这 45 个字符。

TLS 内每行一条 UTF-8 JSON 消息。

1. 手机校验证书指纹后发送 `hello`，携带 `version`、`token`、`device` 和 `backend`。MCP 校验令牌并回复 `paired`。
2. 手机获得本地确认或匹配已保存的信任后发送 `ready` 和 `capabilities`。此后 MCP 可发送带字符串 `id`、操作名 `op` 和参数 `args` 的 `request`。
3. 手机用同一 `id` 返回 `result`。成功时包含 `ok: true`、`data` 和可选的 Base64 JPEG 字段 `image`，失败时包含 `ok: false` 与 `error`。
4. 手机用 `paused` 和 `resumed` 通知状态变化。暂停期间保留心跳和在途响应，拒绝新操作。手机每 15 秒发送 `ping`，MCP 回复 `pong`。心跳超时 45 秒，单次操作超时 30 秒。断开时清除本次授权。

## 界面验收

修改界面时，GitHub Actions 在独立的云端 Android 14 模拟器上用临时签名副本测试启动、页签和空态跳转，截图保存到 `aDrive-ui`。该副本不参与发布。

## 真机验收

JVM 联调以测试函数代替 Android 操作。真机应分别检查无障碍、Shizuku 和 Root 的授权、截图、输入及撤权，并验证两种连接方向、扫码与粘贴、切换 Agent 和取消自动受控。重点确认未授权和暂停期间不能读屏，恢复后旧截图坐标失效，息屏或停止后连接关闭。
