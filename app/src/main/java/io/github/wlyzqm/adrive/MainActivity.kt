package io.github.wlyzqm.adrive

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.font.FontWeight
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
import top.yukonga.miuix.kmp.theme.*

internal val modes = listOf("accessibility", "shizuku", "root")
internal val names = listOf("无障碍", "Shizuku", "Root")
internal const val SHOW_CONNECTION = "io.github.wlyzqm.adrive.SHOW_CONNECTION"

private enum class Page(val title: String, val icon: Int) {
    START("开始", R.drawable.nav_power),
    AGENT("Agent", R.drawable.nav_agents),
    SETTINGS("设置", R.drawable.nav_settings)
}

private class PendingConnection(val offer: PairingOffer, val keep: Boolean)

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
            MiuixTheme(if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) { Drive() }
        }
    }

    private fun message(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    private fun settings(action: String, app: Boolean = false) {
        val intent = Intent(action)
        if (app) intent.data = Uri.parse("package:$packageName")
        if (action == Settings.ACTION_APP_NOTIFICATION_SETTINGS) intent.putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        runCatching { startActivity(intent) }.onFailure { message("请从系统设置中打开此项") }
    }

    @Composable
    private fun Drive() {
        // The approval and rejection callbacks must keep the request ID shown in the dialog.
        val session = SessionService.state.collectAsStateWithLifecycle().value
        val idle = session.phase == Phase.IDLE
        val prefs = remember { getSharedPreferences("connection", MODE_PRIVATE) }
        val store = remember { PairStore(applicationContext) }
        val scope = rememberCoroutineScope()
        val focus = LocalFocusManager.current
        var page by rememberSaveable { mutableStateOf<Page?>(null) }
        var records by remember { mutableStateOf(emptyList<SavedPair>()) }
        var edit by remember { mutableStateOf<ConnectionDraft?>(null) }
        var pending by remember { mutableStateOf<PendingConnection?>(null) }
        var credits by rememberSaveable { mutableStateOf(false) }
        var busy by remember { mutableStateOf(true) }
        var mode by remember { mutableIntStateOf(prefs.getInt("mode", 0).coerceIn(modes.indices)) }
        var commands by remember { mutableStateOf(prefs.getBoolean("commands", false)) }
        var overlay by remember { mutableStateOf(prefs.getBoolean("overlay", true)) }
        var revision by remember { mutableIntStateOf(0) }
        var root by remember { mutableStateOf(false) }
        var checking by remember { mutableStateOf(false) }
        var resumed by remember { mutableStateOf(false) }
        val last = records.firstOrNull { it.lastConnected }

        fun open(next: Page) {
            focus.clearFocus()
            credits = false
            if (next != Page.SETTINGS) pending = null
            page = next
        }

        LaunchedEffect(showConnection) {
            if (showConnection) {
                open(Page.START)
                showConnection = false
            }
        }
        LaunchedEffect(session.rootState) {
            if (session.rootState == "pending") open(Page.START)
        }
        LaunchedEffect(session.phase, session.id) {
            if (session.phase == Phase.PAIRED) open(Page.START)
            if (session.phase == Phase.STARTING && session.trusted) moveTaskToBack(true)
            if (!busy && !idle && session.phase != Phase.ACTIVE && session.phase != Phase.STANDBY) return@LaunchedEffect
            busy = true
            records = withContext(Dispatchers.IO) { store.all() }
            if (page == null) open(if (idle && records.none { it.lastConnected }) Page.AGENT else Page.START)
            busy = false
        }

        fun update(change: () -> Unit, done: () -> Unit) {
            if (busy || !idle) return
            busy = true
            scope.launch {
                try {
                    records = withContext(Dispatchers.IO) { change(); store.all() }
                } catch (_: Exception) {
                    message("保存失败，请重试")
                    return@launch
                } finally {
                    busy = false
                }
                done()
            }
        }

        LifecycleResumeEffect(Unit) {
            revision++
            resumed = true
            onPauseOrDispose { resumed = false }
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

        fun checkRoot(onReady: () -> Unit) {
            if (checking) return
            checking = true
            scope.launch {
                root = withContext(Dispatchers.IO) { AccessState.checkRoot() }
                checking = false
                if (root) onReady() else message("未获得 Root 授权")
            }
        }
        fun authorize() {
            when (mode) {
                0 -> settings(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                1 -> runCatching { AccessState.requestShizuku() }.onFailure { message(it.message ?: "Shizuku 未启动") }
                2 -> checkRoot {}
            }
        }
        fun start(offer: PairingOffer, keep: Boolean) {
            val pair = offer.pair
            if (offer.expired()) {
                pending = null
                message("配对码已过期，请重新获取")
                return
            }
            edit = null
            open(Page.START)
            val intent = Intent(this, SessionService::class.java).setAction(SessionService.CONNECT)
                .putExtra("backend", modes[mode]).putExtra("code", pair.code)
                .putExtra("commands", commands && mode != 0)
                .putExtra("expiresAt", offer.expiresAt)
                .putExtra("name", pair.name).putExtra("remember", keep)
                .putExtra("host", pair.host).putExtra("passive", pair.passive)
                .putExtra("port", pair.port).putExtra("overlay", overlay && canDraw)
            startForegroundService(intent)
        }
        fun connect(pair: SavedPair, keep: Boolean, expiresAt: Long) {
            if (!idle || busy || checking) return
            val offer = PairingOffer(pair, expiresAt)
            when {
                !pair.configured -> { edit = ConnectionDraft(offer); open(Page.AGENT) }
                mode == 2 -> checkRoot { start(offer, keep) }
                ready -> start(offer, keep)
                else -> {
                    pending = PendingConnection(offer, keep)
                    open(Page.SETTINGS)
                }
            }
        }
        LaunchedEffect(pending, ready, busy, checking, resumed) {
            val waiting = pending ?: return@LaunchedEffect
            if (resumed && ready && !busy && !checking && idle && page == Page.SETTINGS) {
                pending = null
                start(waiting.offer, waiting.keep)
            }
        }
        fun command(action: String) {
            startService(Intent(this, SessionService::class.java).setAction(action).putExtra("id", session.id))
            if (action == SessionService.RESUME) moveTaskToBack(true)
        }
        fun rootAction(action: String) {
            startService(Intent(this, SessionService::class.java).setAction(action)
                .putExtra("id", session.id).putExtra("rootRequest", session.rootRequest))
        }

        val current = page ?: return
        val landing = if (idle && last == null) Page.AGENT else Page.START
        BackHandler(current != landing || (current == Page.AGENT && edit != null)) {
            if (current == Page.AGENT && edit != null) edit = null else open(landing)
        }
        Column(Modifier.fillMaxSize().background(MiuixTheme.colorScheme.background).safeDrawingPadding().imePadding(),
            horizontalAlignment = Alignment.CenterHorizontally) {
            val body = Modifier.weight(1f).widthIn(max = 580.dp).fillMaxWidth()
            if (current == Page.START) {
                StartPanel(body, last, session, busy || checking, onRevokeRoot = { rootAction(SessionService.ROOT_REVOKE) }) {
                    when {
                        !idle -> command(SessionService.STOP)
                        last != null -> connect(last, true, 0L)
                        else -> open(Page.AGENT)
                    }
                }
            } else if (credits && current == Page.SETTINGS) {
                Credits(body) { credits = false }
            } else key(current, current == Page.AGENT && edit != null) {
                Column(body.verticalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = 20.dp)) {
                    if (current == Page.AGENT) {
                        AgentPanel(records, edit, session, busy || checking, onEdit = { edit = it },
                            onSave = { pair, launch ->
                                update({ store.save(pair) }) {
                                    if (launch) connect(pair, true, 0L) else edit = null
                                }
                            },
                            onConnect = ::connect,
                            onRevoke = { code -> update({ store.revoke(code) }) { message("下次申请操控需要确认") } },
                            onForget = { code -> update({ store.forget(code) }) { edit = null } },
                            onCommand = ::command)
                    } else {
                        PageTitle("设置")
                        pending?.let { waiting ->
                            Card(Modifier.fillMaxWidth()) {
                                BasicComponent(title = waiting.offer.pair.label, summary = "授权后自动连接",
                                    rightActions = { TextButton("取消", { pending = null }) })
                            }
                        }
                        DeviceSettings(mode, ready, checking, idle && !busy && !checking, records.any { it.trusted },
                            revision, overlay && canDraw, commands, onMode = {
                                mode = it
                                root = false
                                commands = false
                                prefs.edit().putInt("mode", it).putBoolean("commands", false).apply()
                            }, onCommands = {
                                commands = it
                                prefs.edit().putBoolean("commands", it).apply()
                            }, onAuthorize = ::authorize, onOverlay = {
                                if (it && !canDraw) settings(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, true)
                                overlay = it
                                prefs.edit().putBoolean("overlay", it).apply()
                            }, onSettings = ::settings)
                        AboutSection { pending = null; credits = true }
                    }
                }
            }
            NavigationBar(items = Page.entries.map { NavigationItem(it.title, ImageVector.vectorResource(it.icon)) },
                selected = current.ordinal, onClick = { open(Page.entries[it]) }, defaultWindowInsetsPadding = false)
        }
        if (session.phase == Phase.PAIRED && !session.trusted) {
            Approval(session, onCancel = { command(SessionService.REJECT) }, onApprove = { trust ->
                startService(Intent(this, SessionService::class.java).setAction(SessionService.APPROVE)
                    .putExtra("overlay", overlay && canDraw).putExtra("trust", trust).putExtra("id", session.id))
                moveTaskToBack(true)
            })
        }
        if (session.rootState == "pending") {
            key(session.id, session.rootRequest) {
                RootApproval(this, session, resumed, ::rootAction)
            }
        }
    }
}

@Composable
internal fun PageTitle(text: String) {
    Text(text, Modifier.padding(horizontal = 6.dp, vertical = 10.dp), fontSize = 32.sp, fontWeight = FontWeight.SemiBold)
}

@Composable
internal fun Section(name: String) = SmallTitle(name, insideMargin = PaddingValues(8.dp, 13.dp))

@Composable
internal fun Hint(text: String) = Text(text, Modifier.padding(top = 9.dp),
    color = MiuixTheme.colorScheme.onBackgroundVariant, fontSize = 13.sp, lineHeight = 19.sp)

@Composable
internal fun stopColors() = ButtonDefaults.textButtonColors(
    color = Color(0xFFE34641).copy(alpha = 0.12f), textColor = Color(0xFFE34641))
