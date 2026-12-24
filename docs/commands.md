# 设备命令

从 0.3.0 起，Agent 可用 `adrive_command` 查询手机状态或维护第三方应用。手机只接受下表列出的命令和参数组合。

## 开启与调用

1. 在手机「开始」断开连接，进入「设置」，选择 Shizuku 或 Root，打开「允许设备命令」。开关默认关闭，对所有 Agent 生效，切换操控方式后会自动关闭。无障碍模式不支持设备命令。
2. 连接并[申请控制](tools.md#配对和受控)。检查 `adrive_status`，确认 `state` 为 `ready` 且 `capabilities` 包含 `command`。
3. 将命令名和参数逐项放入 `argv`。例如，查询电池状态时，向 `adrive_command` 传入以下 JSON。

```json
{"argv":["dumpsys","battery"]}
```

`argv` 含命令名在内共 1–12 项，每项 1–255 个字符，只接受 ASCII 字母、数字和 `_./:-`。不接受整行命令、脚本、管道或重定向。

`privilege` 默认为 `shell`，以 Android shell 身份（UID 2000）运行。若 Shizuku 由 Root 启动，或手机选择了 Root 操控方式，普通命令仍须先切换到 UID 2000。身份核验失败会拒绝执行，不会改用 Root 重试。

## 查询清单

表中方括号表示可选项，不要把括号传给工具。包名及包名过滤词均须符合包名格式，如 `com.example.app`。

| 用途 | 命令 |
| --- | --- |
| 执行身份、运行时间 | `id`、`id -u`、`uptime` |
| 分区空间 | `df -h /data`、`df -h /system` |
| 屏幕尺寸和密度 | `wm size`、`wm density` |
| 电池、CPU、内存 | `dumpsys battery`、`dumpsys cpuinfo`、`dumpsys meminfo [包名]` |
| 设备与系统属性 | `getprop 属性名`，仅限下列属性 |
| 应用列表 | `pm list packages [筛选项] [包名过滤词]`。筛选项可选一个，`-3` 第三方、`-s` 系统、`-e` 已启用、`-d` 已停用 |
| 应用路径和详情 | `pm path 包名`、`dumpsys package 包名` |

`getprop` 每次只能查询一个属性。

- `ro.product.brand`、`ro.product.manufacturer`、`ro.product.model`、`ro.product.device`
- `ro.product.cpu.abi`、`ro.product.cpu.abilist`
- `ro.build.version.release`、`ro.build.version.sdk`、`ro.build.version.security_patch`

## Root 验证和应用维护

只有 Root 操控方式支持 `privilege: "root"`。仅在用户明确要求时使用，并先确认 `capabilities` 含 `root_command`。该能力表示可以申请验证。授权后可用 UID 0 执行上述查询和以下两项维护操作。

| 操作 | 传给 `adrive_command` 的参数 |
| --- | --- |
| 强行停止当前 Android 用户的应用 | `{"argv":["am","force-stop","com.example.app"],"privilege":"root"}` |
| 按使用情况预编译应用 | `{"argv":["cmd","package","compile","-m","speed-profile","-f","com.example.app"],"privilege":"root"}` |

将示例包名换成已安装的第三方应用。手机会拒绝系统应用、更新过的系统应用、aDrive 自身、与 aDrive 共用 UID 的应用，以及无法核实身份的目标。

**只有高级 Root 命令首次申请需要验证。** 工具返回 `{"state":"awaiting_root","executed":false}`，命令不会执行或排队。用户点手机悬浮条上的金色盾牌或授权通知，在当前画面上方核对 Agent 和命令，点「验证身份」，按系统提示使用生物识别方式或锁屏凭据验证。两种提醒都关闭时可在「开始」点「查看申请」。

| `adrive_status.rootState` | 后续操作 |
| --- | --- |
| `off` | 本次受控尚未申请高级命令 |
| `pending` | 等待手机验证。截图、输入和其他操作均暂停，仍可查询状态或释放控制权 |
| `granted` | 等待 `state` 为 `ready` 后，显式重发所需命令。本次受控内后续高级命令无需逐条确认 |
| `denied` | 已拒绝或收回。本次受控不会再次弹窗，请勿反复申请 |

验证失败、取消、60 秒内未完成验证或验证期间暂停，都会拒绝申请。已授权后暂停再继续会保留权限，如需收回，在手机「开始」点「收回」。结束受控时授权失效，下次受控仍需验证，信任 Agent 也不会跳过此步骤。

## 执行结果

执行后检查 `executed`、`uid` 和 `exitCode`。退出码非零时查看 `output`，其中标准输出与错误输出合并，最多 32 KiB，超出时 `truncated` 为 `true`。命令执行限时 15 秒。超时或断线后先核实手机状态，避免重复执行。继续按截图定位时，请重新截图。
