package io.github.wlyzqm.adrive

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.wlyzqm.adrive.control.AccessState
import io.github.wlyzqm.adrive.control.DriveAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.extra.SuperArrow
import top.yukonga.miuix.kmp.extra.SuperSwitch
import top.yukonga.miuix.kmp.theme.*
import java.net.NetworkInterface

private val modes = listOf("accessibility", "shizuku", "root")
private val names = listOf("无障碍", "Shizuku", "Root")
internal const val SHOW_CONNECTION = "io.github.wlyzqm.adrive.SHOW_CONNECTION"
internal fun backendName(backend: String) = names[modes.indexOf(backend)]
private val descriptions = listOf("可读控件和输入中文", "需运行 Shizuku", "通过设备上的 su 管理器授权")

class MainActivity : ComponentActivity() {
    private var showConnection by mutableStateOf(false)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == SHOW_CONNECTION) showConnection = true
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.decorView.filterTouchesWhenObscured = true
        setContent {
            MiuixTheme(if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Drive()
            }
        }
    }

    private fun notifyUser(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun settings(action: String, app: Boolean = false) {
        val intent = Intent(action)
        if (app) intent.data = Uri.parse("package:$packageName")
        if (action == Settings.ACTION_APP_NOTIFICATION_SETTINGS) intent.putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        runCatching { startActivity(intent) }.onFailure { notifyUser("请从系统设置中打开此项") }
    }

    @Composable
    private fun Drive() {
        val session by SessionService.state.collectAsStateWithLifecycle()
        val idle = session.phase == Phase.IDLE
        val prefs = remember { getSharedPreferences("connection", MODE_PRIVATE) }
        val store = remember { PairStore(applicationContext) }
        val scope = rememberCoroutineScope()
        var tab by rememberSaveable { mutableIntStateOf(if (idle) 0 else 1) }
        var extras by rememberSaveable { mutableStateOf(false) }
        var mode by rememberSaveable { mutableIntStateOf(prefs.getInt("mode", 0)) }
        var overlay by rememberSaveable { mutableStateOf(prefs.getBoolean("overlay", true)) }
        var root by remember { mutableStateOf(false) }
        var checking by remember { mutableStateOf(false) }
        var revision by remember { mutableIntStateOf(0) }
        var busy by remember { mutableStateOf(true) }
        var records by remember { mutableStateOf(emptyList<SavedPair>()) }
        var selected by remember { mutableStateOf<SavedPair?>(null) }
        var passive by rememberSaveable { mutableStateOf(false) }
        var host by rememberSaveable { mutableStateOf("") }
        var port by rememberSaveable { mutableStateOf("7878") }
        val remembered = records.any { it.code == selected?.code }
        val focus = LocalFocusManager.current
        fun open(index: Int) {
            focus.clearFocus()
            tab = index
            extras = false
        }
        fun choose(pair: SavedPair?) {
            selected = pair
            host = pair?.host.orEmpty()
            port = (pair?.port ?: 7878).toString()
            passive = pair?.passive ?: false
        }

        LaunchedEffect(showConnection) {
            if (showConnection) {
                open(1)
                showConnection = false
            }
        }

        LaunchedEffect(session.phase) {
            if (session.phase == Phase.PAIRED) open(1)
            if (session.phase == Phase.STARTING && session.trusted) moveTaskToBack(true)
            if (!busy && !idle && session.phase != Phase.ACTIVE) return@LaunchedEffect
            val list = withContext(Dispatchers.IO) { store.all() }
            records = list
            if (selected == null) {
                list.firstOrNull()?.let { choose(it) }
            } else {
                selected = list.find { it.code == selected?.code } ?: selected
            }
            busy = false
        }

        fun update(message: String, use: Boolean = false, action: () -> Unit) {
            if (busy || !idle) return
            busy = true
            scope.launch {
                try {
                    val refreshed = withContext(Dispatchers.IO) { action(); store.all() }
                    val old = selected
                    records = refreshed
                    val existing = refreshed.find { it.code == old?.code }
                    when {
                        use -> { choose(refreshed.first()); open(1) }
                        existing != null -> selected = existing
                        remembered -> choose(refreshed.firstOrNull())
                    }
                    if (message.isNotEmpty()) notifyUser(message)
                } catch (_: Exception) {
                    notifyUser("保存失败，请重试")
                } finally {
                    busy = false
                }
            }
        }

        LifecycleResumeEffect(Unit) {
            revision++
            onPauseOrDispose {}
        }
        DisposableEffect(Unit) {
            val listener = Shizuku.OnRequestPermissionResultListener { _, _ -> revision++ }
            val connected = Shizuku.OnBinderReceivedListener { revision++ }
            val dead = Shizuku.OnBinderDeadListener { revision++ }
            Shizuku.addRequestPermissionResultListener(listener)
            Shizuku.addBinderReceivedListener(connected)
            Shizuku.addBinderDeadListener(dead)
            onDispose {
                Shizuku.removeRequestPermissionResultListener(listener)
                Shizuku.removeBinderReceivedListener(connected)
                Shizuku.removeBinderDeadListener(dead)
            }
        }
        val accessible by DriveAccessibilityService.connected.collectAsStateWithLifecycle()
        val ready = remember(revision, mode, root, accessible) {
            when (mode) {
                0 -> accessible
                1 -> AccessState.shizukuReady()
                else -> root
            }
        }
        val canDraw = remember(revision) { Settings.canDrawOverlays(this) }
        fun setOverlay(enabled: Boolean) {
            if (enabled && !canDraw) settings(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, true)
            overlay = enabled
            prefs.edit().putBoolean("overlay", enabled).apply()
        }

        fun authorize() {
            when (mode) {
                0 -> settings(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                1 -> runCatching { AccessState.requestShizuku() }
                    .onFailure { notifyUser(it.message ?: "Shizuku 未启动") }
                2 -> if (!checking) scope.launch {
                    checking = true
                    root = withContext(Dispatchers.IO) { AccessState.checkRoot() }
                    checking = false
                    if (!root) notifyUser("未获得 Root 授权")
                }
            }
        }

        fun endpoint(): SavedPair? {
            val pair = selected ?: return null
            val number = port.toIntOrNull()
            if (number == null || number !in 1..65535) {
                notifyUser("端口范围为 1–65535")
                return null
            }
            val address = host.trim().removeSurrounding("[", "]")
            if (!passive && (address.isBlank() || '/' in address || address.any { it.isWhitespace() })) {
                notifyUser("请填写 MCP 的 IP 地址或主机名")
                return null
            }
            return pair.copy(host = address, passive = passive, port = number)
        }

        fun connect() {
            val pair = endpoint() ?: return
            prefs.edit().putInt("mode", mode).putBoolean("overlay", overlay).apply()
            val intent = Intent(this, SessionService::class.java).setAction(SessionService.CONNECT)
                .putExtra("backend", modes[mode]).putExtra("code", pair.code)
                .putExtra("name", pair.name).putExtra("remember", remembered)
                .putExtra("host", pair.host).putExtra("passive", passive)
                .putExtra("port", pair.port).putExtra("overlay", overlay && canDraw)
            open(1)
            startForegroundService(intent)
        }

        val auto = selected?.trustedBackend == modes[mode]
        val configured = selected != null && (passive || host.isNotBlank())
        val title = when {
            extras -> "后台与提醒"
            tab == 0 -> "aDrive"
            tab == 1 -> "连接"
            else -> "Agent"
        }
        val action = when {
            !idle -> "管理连接"
            !ready -> if (checking) "等待授权" else "授权${names[mode]}"
            selected == null -> "选择 Agent"
            !configured -> "设置连接"
            auto -> if (passive) "监听并自动受控" else "连接并启动受控"
            passive -> "开始监听"
            else -> "连接"
        }
        fun primaryAction() {
            when {
                !idle -> open(1)
                !ready -> authorize()
                selected == null -> open(2)
                !configured && tab == 0 -> open(1)
                else -> connect()
            }
        }
        BackHandler(extras || tab != 0) { open(0) }
        val colors = MiuixTheme.colorScheme
        Column(Modifier.fillMaxSize().background(colors.background).safeDrawingPadding().imePadding(),
            horizontalAlignment = Alignment.CenterHorizontally) {
            key(tab, extras, session.phase) {
                Column(Modifier.weight(1f).widthIn(max = 580.dp).fillMaxWidth()
                    .verticalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = 20.dp)) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(title, Modifier.weight(1f), fontSize = 32.sp, fontWeight = FontWeight.SemiBold)
                        val dot = when (session.phase) {
                            Phase.IDLE -> colors.onBackgroundVariant
                            Phase.ACTIVE -> Color(0xFFE44B46)
                            else -> colors.primary
                        }
                        Box(Modifier.size(8.dp).background(dot, CircleShape))
                        Spacer(Modifier.width(7.dp))
                        Text(session.phase.label, fontSize = 14.sp, color = colors.onBackgroundVariant)
                    }
                    when {
                        extras -> Permissions(revision, overlay && canDraw, ::setOverlay) { extras = false }
                        tab == 2 -> AgentPanel(records, selected, idle, busy,
                            onUse = { pair, keep ->
                                val item = if (selected != null || records.any { it.code == pair.code }) pair
                                    else pair.copy(host = host.trim(), port = port.toIntOrNull()?.takeIf { it in 1..65535 } ?: 7878, passive = passive)
                                if (keep) update("", use = true) { store.save(item) }
                                else { choose(item); open(1) }
                            },
                            onRevoke = { update("下次连接需确认") { store.revoke(it) } },
                            onRename = { code, name -> update("名称已保存") { store.rename(code, name) } },
                            onForget = { update("已移除 Agent") { store.forget(it) } })
                        tab == 1 && !idle -> SessionPanel(session, overlay && canDraw, ::setOverlay)
                        else -> {
                            if (tab == 0) {
                                Section("操控方式")
                                Card(Modifier.fillMaxWidth()) {
                                    Box(Modifier.padding(horizontal = 14.dp).padding(top = 14.dp)) {
                                        TabRowWithContour(names, mode, height = 46.dp, minWidth = 74.dp,
                                            onTabSelected = if (idle) ({ mode = it }) else null)
                                    }
                                    SuperArrow(title = when {
                                        ready -> "已授权"
                                        mode == 2 && checking -> "等待授权"
                                        else -> "授权${names[mode]}"
                                    }, summary = descriptions[mode], enabled = idle, onClick = ::authorize)
                                }
                            }
                            Section("目标设备")
                            Card(Modifier.fillMaxWidth()) {
                                SuperArrow(title = selected?.label ?: "选择 Agent",
                                    summary = selected?.let { "TLS  ${Pairing(it.code).fingerprint}" },
                                    onClick = { open(2) })
                                if (tab == 0) {
                                    SuperArrow(title = if (passive) "手机等待连接" else "手机主动连接",
                                        rightText = if (!idle) session.peer else if (passive) "端口 $port"
                                            else if (host.isBlank()) "未设置" else "$host:$port",
                                        onClick = { open(1) })
                                } else {
                                    SuperArrow(title = "操控方式", rightText = names[mode], onClick = { open(0) })
                                }
                            }
                            if (tab == 1) {
                                Section("连接方式")
                                Card(Modifier.fillMaxWidth(), insideMargin = PaddingValues(14.dp)) {
                                    TabRowWithContour(listOf("手机主动连接", "手机等待连接"),
                                        if (passive) 1 else 0, minWidth = 110.dp, height = 46.dp) { passive = it == 1 }
                                    Spacer(Modifier.height(14.dp))
                                    if (passive) LocalAddresses()
                                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        if (!passive) {
                                            TextField(host, { host = it.take(253) }, Modifier.weight(1f),
                                                label = "MCP 地址", singleLine = true,
                                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                                        }
                                        TextField(port, { port = it.filter(Char::isDigit).take(5) },
                                            if (passive) Modifier.fillMaxWidth() else Modifier.width(96.dp),
                                            label = "端口", singleLine = true,
                                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                                    }
                                }
                                if (remembered) {
                                    Spacer(Modifier.height(12.dp))
                                    TextButton("保存连接设置", {
                                        endpoint()?.let { pair ->
                                            update("已保存") { store.save(pair) }
                                        }
                                    }, Modifier.fillMaxWidth(), enabled = !busy)
                                }
                            }
                            if (session.message.isNotBlank()) Hint(session.message)
                            Spacer(Modifier.height(20.dp))
                            TextButton(action, ::primaryAction,
                                modifier = Modifier.fillMaxWidth(), enabled = !checking && !busy,
                                colors = ButtonDefaults.textButtonColorsPrimary())
                            if (tab == 0) {
                                Spacer(Modifier.height(18.dp))
                                Card(Modifier.fillMaxWidth()) {
                                    SuperArrow(title = "后台与提醒", rightText = "可选", onClick = { extras = true })
                                }
                            }
                        }
                    }
                }
            }
            NavigationBar(
                items = listOf(
                    NavigationItem("首页", ImageVector.vectorResource(R.drawable.nav_home)),
                    NavigationItem("连接", ImageVector.vectorResource(R.drawable.nav_connection)),
                    NavigationItem("Agent", ImageVector.vectorResource(R.drawable.nav_agents))
                ),
                selected = tab, onClick = ::open, defaultWindowInsetsPadding = false
            )
        }
    }

    @Composable
    private fun SessionPanel(session: SessionState, overlay: Boolean, onOverlay: (Boolean) -> Unit) {
        val approval = session.phase == Phase.PAIRED
        val active = session.phase == Phase.ACTIVE
        val paused = session.phase == Phase.PAUSED
        var trust by rememberSaveable(session.id) { mutableStateOf(false) }
        Section(if (approval) "确认本次连接" else "当前连接")
        Card(Modifier.fillMaxWidth(), insideMargin = PaddingValues(20.dp)) {
            Text(session.agent.ifBlank { session.peer }, fontSize = 23.sp, fontWeight = FontWeight.Medium)
            if (session.agent.isNotEmpty()) Hint(session.peer)
            Hint("${names[modes.indexOf(session.backend)]}   ·   TLS 指纹  ${session.fingerprint}")
            if (session.phase == Phase.LISTENING) LocalAddresses()
            if (paused) Hint("操控和读屏已暂停，连接仍保留。")
            if (approval || active) {
                Spacer(Modifier.height(20.dp))
                Text("对方可以读取屏幕、截图、打开应用、点击和输入文字。", lineHeight = 25.sp)
                Hint("息屏或断开连接后，本次授权结束。")
            }
        }
        if (approval) {
            Spacer(Modifier.height(14.dp))
            Card(Modifier.fillMaxWidth()) {
                SuperSwitch(checked = overlay, onCheckedChange = onOverlay, title = "悬浮控制条",
                    summary = "随时暂停或断开，拖动可移位")
                if (session.rememberCode) {
                    SuperSwitch(checked = trust, onCheckedChange = { trust = it }, title = "信任此 Agent",
                        summary = "下次通过 ${backendName(session.backend)} 连接时自动进入受控模式")
                }
            }
        }
        Spacer(Modifier.height(24.dp))
        if (approval) {
            TextButton("启动受控模式", onClick = {
                startService(Intent(this, SessionService::class.java).setAction(SessionService.APPROVE)
                    .putExtra("overlay", overlay).putExtra("trust", trust)
                    .putExtra("id", session.id))
                moveTaskToBack(true)
            }, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.textButtonColorsPrimary())
            Spacer(Modifier.height(12.dp))
        }
        if (active || paused) {
            TextButton(if (paused) "继续操控" else "暂停操控", onClick = {
                startService(Intent(this, SessionService::class.java)
                    .setAction(if (paused) SessionService.RESUME else SessionService.PAUSE)
                    .putExtra("id", session.id))
                if (paused) moveTaskToBack(true)
            }, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.textButtonColorsPrimary())
            Spacer(Modifier.height(12.dp))
        }
        TextButton(if (active) "停止受控并断开" else "断开连接", onClick = {
            startService(Intent(this, SessionService::class.java).setAction(SessionService.STOP))
        }, modifier = Modifier.fillMaxWidth(), colors = stopColors())
    }

    @Composable
    private fun Permissions(revision: Int, overlay: Boolean, onOverlay: (Boolean) -> Unit, onDone: () -> Unit) {
        val notifications = remember(revision) { getSystemService(NotificationManager::class.java)!!.areNotificationsEnabled() }
        val exempt = remember(revision) { getSystemService(PowerManager::class.java)!!.isIgnoringBatteryOptimizations(packageName) }
        val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) settings(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        }
        Section("会话提醒")
        Card(Modifier.fillMaxWidth()) {
            SuperArrow(title = "常驻通知", summary = "从通知栏断开连接",
                rightText = if (notifications) "已开启" else "未开启", onClick = {
                    if (!notifications && Build.VERSION.SDK_INT >= 33) launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    else settings(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                })
            SuperSwitch(checked = overlay, onCheckedChange = onOverlay, title = "悬浮控制条",
                summary = "暂停、继续或断开，拖动可移位")
        }
        Section("后台运行")
        Card(Modifier.fillMaxWidth()) {
            SuperArrow(title = "电池优化", summary = "在列表中选择 aDrive，允许后台高耗电",
                rightText = if (exempt) "无限制" else "系统管理",
                onClick = { settings(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS) })
            SuperArrow(title = "应用设置", summary = "后台活动、自启动和厂商保活选项",
                onClick = { settings(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, true) })
        }
        Spacer(Modifier.height(24.dp))
        TextButton("完成", onClick = onDone, modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.textButtonColorsPrimary())
    }
}

@Composable
internal fun Section(name: String) = SmallTitle(name, insideMargin = PaddingValues(8.dp, 13.dp))

@Composable
internal fun Hint(text: String) = Text(text, Modifier.padding(top = 9.dp),
    color = MiuixTheme.colorScheme.onBackgroundVariant, fontSize = 13.sp, lineHeight = 19.sp)

@Composable
private fun LocalAddresses() {
    val addresses by produceState("正在读取本机地址") {
        value = withContext(Dispatchers.IO) {
            runCatching {
                NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
                    .flatMap { it.inetAddresses.toList() }
                    .filterNot { it.isLinkLocalAddress || it.isLoopbackAddress }
                    .mapNotNull { it.hostAddress }.distinct().joinToString("\n")
            }.getOrNull().orEmpty().ifBlank { "未找到本机地址" }
        }
    }
    Text(addresses, Modifier.padding(bottom = 14.dp), fontSize = 15.sp, lineHeight = 21.sp)
}


@Composable
internal fun stopColors() = ButtonDefaults.textButtonColors(
    color = Color(0xFFE34641).copy(alpha = 0.12f), textColor = Color(0xFFE34641))
