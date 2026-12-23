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
private val descriptions = listOf("可读控件和输入中文", "需运行 Shizuku", "通过设备上的 su 管理器授权")

class MainActivity : ComponentActivity() {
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
        val prefs = remember { getSharedPreferences("connection", MODE_PRIVATE) }
        var mode by rememberSaveable { mutableIntStateOf(prefs.getInt("mode", 0)) }
        var passive by rememberSaveable { mutableStateOf(prefs.getBoolean("passive", false)) }
        var host by rememberSaveable { mutableStateOf(prefs.getString("host", "").orEmpty()) }
        var port by rememberSaveable { mutableStateOf(prefs.getString("port", "7878").orEmpty()) }
        var overlay by rememberSaveable { mutableStateOf(prefs.getBoolean("overlay", true)) }
        var code by remember { mutableStateOf("") }
        val store = remember { PairStore(applicationContext) }
        var saved by remember { mutableStateOf<SavedPair?>(null) }
        var rememberCode by rememberSaveable { mutableStateOf(prefs.getBoolean("remember", true)) }
        var storageBusy by remember { mutableStateOf(false) }
        var extras by rememberSaveable { mutableStateOf(false) }
        var root by remember { mutableStateOf(false) }
        var checking by remember { mutableStateOf(false) }
        var revision by remember { mutableIntStateOf(0) }
        val scope = rememberCoroutineScope()
        LaunchedEffect(session.phase) {
            if (session.phase == Phase.IDLE && rememberCode) {
                saved = withContext(Dispatchers.IO) { store.load() }
                if (code.isEmpty()) code = saved?.code.orEmpty()
            }
            if (session.phase == Phase.STARTING && session.trusted) moveTaskToBack(true)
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

        fun changeSavedPair(keep: Boolean) {
            if (storageBusy) return
            rememberCode = keep
            prefs.edit().putBoolean("remember", keep).apply()
            val previous = saved
            storageBusy = true
            scope.launch {
                try {
                    saved = withContext(Dispatchers.IO) {
                        if (!keep) store.clear()
                        else if (previous != null) store.save(previous.code, null)
                        store.load()
                    }
                    if (!keep && code == previous?.code) code = ""
                } catch (_: Exception) {
                    notifyUser("更新配对信息失败")
                } finally {
                    storageBusy = false
                }
            }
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

        fun connect() {
            val number = port.toIntOrNull()
            if (number == null || number !in 1..65535) return notifyUser("端口范围为 1–65535")
            val address = host.trim().removeSurrounding("[", "]")
            if (!passive && (address.isBlank() || '/' in address || address.any { it.isWhitespace() })) {
                return notifyUser("请填写 MCP 的 IP 地址或主机名")
            }
            if (!Pairing.valid(code)) return notifyUser("请粘贴完整的配对码")
            prefs.edit().putInt("mode", mode).putBoolean("passive", passive)
                .putString("host", address).putString("port", port).putBoolean("overlay", overlay).apply()
            val intent = Intent(this, SessionService::class.java).setAction(SessionService.CONNECT)
                .putExtra("backend", modes[mode]).putExtra("code", code)
                .putExtra("remember", rememberCode)
                .putExtra("port", number).putExtra("overlay", overlay && canDraw)
            if (!passive) intent.putExtra("host", address)
            startForegroundService(intent)
        }

        BackHandler(extras) { extras = false }
        val colors = MiuixTheme.colorScheme
        Box(Modifier.fillMaxSize().background(colors.background).safeDrawingPadding().imePadding(),
            contentAlignment = Alignment.TopCenter) {
            key(extras, session.phase) {
                Column(Modifier.widthIn(max = 580.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(horizontal = 18.dp, vertical = 20.dp)) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(if (extras) "后台与提醒" else "aDrive", Modifier.weight(1f),
                            fontSize = 32.sp, fontWeight = FontWeight.SemiBold)
                        if (!extras) {
                            val dot = when (session.phase) {
                                Phase.IDLE -> colors.onBackgroundVariant
                                Phase.ACTIVE -> Color(0xFFE44B46)
                                else -> colors.primary
                            }
                            Box(Modifier.size(8.dp).background(dot, CircleShape))
                            Spacer(Modifier.width(7.dp))
                            Text(session.phase.label, fontSize = 14.sp, color = colors.onBackgroundVariant)
                        }
                    }
                    if (session.phase != Phase.IDLE) {
                        SessionPanel(session, overlay && canDraw, ::setOverlay)
                    } else if (extras) {
                        Permissions(revision, overlay && canDraw, ::setOverlay) { extras = false }
                    } else {
                        Section("操控方式")
                        Card(Modifier.fillMaxWidth()) {
                            Box(Modifier.padding(horizontal = 14.dp).padding(top = 14.dp)) {
                                TabRowWithContour(names, mode, height = 46.dp, minWidth = 74.dp) { mode = it }
                            }
                            SuperArrow(title = when {
                                ready -> "已授权"
                                mode == 2 && checking -> "等待授权"
                                else -> "授权${names[mode]}"
                            }, summary = descriptions[mode], onClick = ::authorize)
                        }
                        Section("连接到 Agent")
                        Card(Modifier.fillMaxWidth(), insideMargin = PaddingValues(14.dp)) {
                            TabRowWithContour(listOf("手机主动连接", "手机等待连接"), if (passive) 1 else 0,
                                minWidth = 110.dp, height = 46.dp) { passive = it == 1 }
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
                            Spacer(Modifier.height(10.dp))
                            TextField(code, { code = it.trim().take(64) }, Modifier.fillMaxWidth(),
                                label = "配对码", singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                            if (code.isEmpty()) Hint("在 MCP 主机运行 node dist/index.js --pairing")
                            else if (!Pairing.valid(code)) Hint("配对码需要 45 位，已输入 ${code.length} 位")
                            SuperSwitch(checked = rememberCode, title = "记住配对码",
                                onCheckedChange = ::changeSavedPair, enabled = !storageBusy,
                                insideMargin = PaddingValues(horizontal = 3.dp, vertical = 12.dp))
                            val trustedMode = saved?.trustedBackend
                            if (trustedMode != null) {
                                SuperArrow(title = "撤销信任", rightText = names.getOrNull(modes.indexOf(trustedMode)),
                                    insideMargin = PaddingValues(horizontal = 3.dp, vertical = 8.dp),
                                    onClick = { changeSavedPair(true) })
                            }
                        }
                        if (session.message.isNotBlank()) Hint(session.message)
                        Spacer(Modifier.height(20.dp))
                        TextButton(when {
                            !ready -> "授权${names[mode]}"
                            saved?.trusts(code, modes[mode]) == true && rememberCode ->
                                if (passive) "监听并自动受控" else "连接并启动受控"
                            passive -> "开始监听"
                            else -> "连接"
                        }, onClick = { if (ready) connect() else authorize() },
                            modifier = Modifier.fillMaxWidth(), enabled = !checking && !storageBusy,
                            colors = ButtonDefaults.textButtonColorsPrimary())
                        Spacer(Modifier.height(18.dp))
                        Card(Modifier.fillMaxWidth()) {
                            SuperArrow(title = "后台与提醒", rightText = "可选", onClick = { extras = true })
                        }
                    }
                }
            }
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
            Text(session.peer, fontSize = 23.sp, fontWeight = FontWeight.Medium)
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
                        summary = "下次以相同方式连接时自动启动受控")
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
        }, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.textButtonColors(
            color = Color(0xFFE34641).copy(alpha = 0.12f), textColor = Color(0xFFE34641)))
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
private fun Section(name: String) = SmallTitle(name, insideMargin = PaddingValues(8.dp, 13.dp))

@Composable
private fun Hint(text: String) = Text(text, Modifier.padding(top = 9.dp),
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
