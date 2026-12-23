package io.github.wlyzqm.adrive

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import io.github.wlyzqm.adrive.control.AccessState
import io.github.wlyzqm.adrive.control.ControlEngine
import io.github.wlyzqm.adrive.control.DriveAccessibilityService
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.BindException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

internal enum class Phase(val label: String) {
    IDLE("未连接"), DIALING("正在连接"), LISTENING("等待 MCP 连接"),
    PAIRED("等待确认"), STARTING("正在启动"), ACTIVE("受控中"), PAUSED("已暂停")
}

internal data class SessionState(
    val phase: Phase = Phase.IDLE,
    val peer: String = "",
    val fingerprint: String = "",
    val backend: String = "",
    val agent: String = "",
    val rememberCode: Boolean = false,
    val trusted: Boolean = false,
    val message: String = "",
    val id: Long = 0
)

class SessionService : Service() {
    companion object {
        const val CONNECT = "connect"
        const val APPROVE = "approve"
        const val PAUSE = "pause"
        const val RESUME = "resume"
        const val STOP = "stop"
        private const val CHANNEL = "control"
        private val current = MutableStateFlow(SessionState())
        internal val state = current.asStateFlow()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var link: PhoneLink? = null
    private var engine: ControlEngine? = null
    private var bar: ControlBar? = null
    private var changing = false
    private var pendingPair: SavedPair? = null
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = end("息屏已断开")
    }

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java)!!.createNotificationChannel(
            NotificationChannel(CHANNEL, "受控会话", NotificationManager.IMPORTANCE_LOW)
        )
        registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF))
        scope.launch {
            DriveAccessibilityService.connected.collect { enabled ->
                if (!enabled && current.value.backend == "accessibility") end("无障碍服务已关闭")
            }
        }
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            CONNECT -> if (link == null) connect(intent)
            APPROVE -> if (current.value.id == intent.getLongExtra("id", -1L)) {
                approve(intent.getBooleanExtra("overlay", false), intent.getBooleanExtra("trust", false))
            }
            PAUSE -> if (current.value.phase == Phase.ACTIVE) toggle()
            RESUME -> if (current.value.phase == Phase.PAUSED && current.value.id == intent.getLongExtra("id", -1L)) toggle()
            STOP -> end("已停止")
        }
        if (link == null) stopSelf(startId)
        return START_NOT_STICKY
    }

    private fun connect(intent: Intent) {
        val address = intent.getStringExtra("host").orEmpty()
        val host = address.takeUnless { intent.getBooleanExtra("passive", false) }
        val port = intent.getIntExtra("port", 7878)
        val backend = intent.getStringExtra("backend") ?: return
        val code = intent.getStringExtra("code").orEmpty()
        val pairing = Pairing(code)
        val rememberCode = intent.getBooleanExtra("remember", false)
        val overlay = intent.getBooleanExtra("overlay", false)
        val name = intent.getStringExtra("name").orEmpty()
        pendingPair = if (rememberCode) SavedPair(code, null, name, address, port, host == null) else null
        val connection = PhoneLink(host, port, pairing, backend, Build.MODEL)
        link = connection
        val initial = SessionState(
            if (host == null) Phase.LISTENING else Phase.DIALING,
            host?.let { "$it:$port" } ?: "端口 $port",
            pairing.fingerprint, backend, agent = name, rememberCode = rememberCode, id = System.nanoTime()
        )
        try {
            publish(initial)
        } catch (e: SecurityException) {
            end("前台服务未获授权")
            return
        }
        scope.launch {
            try {
                connection.run(
                    onPaired = { peer ->
                        launch(Dispatchers.Main) {
                            val trusted = rememberCode && withContext(Dispatchers.IO) {
                                PairStore(applicationContext).all().any { it.trusts(code, backend) }
                            }
                            if (link === connection) {
                                publish(initial.copy(phase = Phase.PAIRED, peer = peer, trusted = trusted))
                                if (trusted) approve(overlay, true)
                            }
                        }
                    },
                    onDisconnect = {
                        launch(Dispatchers.Main) {
                            if (link === connection) end("连接已断开")
                        }
                    }
                )
            } catch (e: Exception) {
                if (link === connection) end(when (e) {
                    is BindException -> "端口不可用，请更换端口"
                    is SSLException -> "未通过 TLS 校验，请核对配对码与系统时间"
                    is SocketTimeoutException -> "连接超时，请检查网络"
                    is ConnectException, is UnknownHostException -> "无法连接 MCP，请检查地址和端口"
                    else -> "连接已断开，请检查配对码和 MCP 状态"
                })
            }
        }
    }

    private fun approve(overlay: Boolean, trust: Boolean) {
        val connection = link ?: return
        val paired = current.value
        if (paired.phase != Phase.PAIRED) return
        if (!getSystemService(PowerManager::class.java)!!.isInteractive ||
            getSystemService(KeyguardManager::class.java)!!.isDeviceLocked) {
            end("请解锁手机后重试")
            return
        }
        publish(paired.copy(phase = Phase.STARTING))
        scope.launch {
            try {
                when (paired.backend) {
                    "accessibility" -> check(AccessState.accessibilityReady()) { "请启用无障碍服务" }
                    "shizuku" -> check(AccessState.shizukuReady()) { "请启动并授权 Shizuku" }
                }
                val pair = pendingPair
                pendingPair = null
                if (pair != null) {
                    withContext(Dispatchers.IO) {
                        val grant = if (trust && !paired.trusted) paired.backend else null
                        PairStore(applicationContext).save(pair, approvedBackend = grant)
                    }
                    if (link !== connection) return@launch
                }
                if (overlay && Settings.canDrawOverlays(this@SessionService)) {
                    bar = ControlBar(this@SessionService, ::toggle) { end("已停止") }.also { it.show() }
                }
                val control = ControlEngine(applicationContext, paired.backend)
                engine = control
                // Let the pairing activity leave the foreground before the first capture.
                delay(350)
                if (link !== connection) return@launch
                withContext(Dispatchers.IO) { connection.approve(control.capabilities, control::execute) }
                if (link !== connection) return@launch
                publish(paired.copy(phase = Phase.ACTIVE))
            } catch (e: Exception) {
                if (link === connection) end(e.message ?: "启动失败")
            }
        }
    }

    private fun toggle() {
        val connection = link ?: return
        val state = current.value
        if (changing || state.phase !in listOf(Phase.ACTIVE, Phase.PAUSED)) return
        changing = true
        scope.launch {
            try {
                if (state.phase == Phase.ACTIVE) {
                    connection.blockRequests()
                    bar?.setPaused(true)
                    publish(state.copy(phase = Phase.PAUSED))
                    engine?.close()
                    engine = null
                    withContext(Dispatchers.IO) { connection.announcePause() }
                } else {
                    check(!getSystemService(KeyguardManager::class.java)!!.isDeviceLocked) { "请解锁手机" }
                    val control = ControlEngine(applicationContext, state.backend)
                    engine = control
                    withContext(Dispatchers.IO) { connection.resume(control::execute) }
                    if (link !== connection) return@launch
                    bar?.setPaused(false)
                    publish(state.copy(phase = Phase.ACTIVE))
                }
            } catch (e: Exception) {
                if (link === connection) end(e.message ?: "连接已断开")
            } finally {
                if (link === connection) changing = false
            }
        }
    }

    private fun publish(state: SessionState) {
        val immutable = PendingIntent.FLAG_IMMUTABLE
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).setAction(SHOW_CONNECTION), immutable)
        val stop = PendingIntent.getService(this, 0, Intent(this, SessionService::class.java).setAction(STOP), immutable)
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_link)
            .setContentTitle("aDrive · ${state.phase.label}").setContentText(state.peer)
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .apply {
                if (state.phase == Phase.ACTIVE) {
                    val pause = PendingIntent.getService(this@SessionService, 0,
                        Intent(this@SessionService, SessionService::class.java).setAction(PAUSE), immutable)
                    addAction(Notification.Action.Builder(null, "暂停", pause).build())
                }
            }
            .addAction(Notification.Action.Builder(null, "断开", stop).build())
            .apply { if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE) }
            .build()
        startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        current.value = state
    }

    private fun end(message: String) {
        val old = link
        link = null
        pendingPair = null
        changing = false
        engine?.close()
        engine = null
        old?.close()
        bar?.hide()
        bar = null
        current.value = SessionState(message = message)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (link != null) end("已停止")
        scope.cancel()
        unregisterReceiver(screenOff)
        super.onDestroy()
    }
}
