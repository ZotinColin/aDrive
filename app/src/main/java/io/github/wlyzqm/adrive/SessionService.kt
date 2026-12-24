package io.github.wlyzqm.adrive

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import io.github.wlyzqm.adrive.control.AccessState
import io.github.wlyzqm.adrive.control.CommandAccess
import io.github.wlyzqm.adrive.control.ControlEngine
import io.github.wlyzqm.adrive.control.DriveAccessibilityService
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException
import java.net.BindException
import java.net.ProtocolException
import javax.net.ssl.SSLException

internal enum class Phase(val label: String) {
    IDLE("未连接"), DIALING("等待主机上线"), LISTENING("等待主机连接"),
    STANDBY("在线 · 待命"), PAIRED("等待确认"), STARTING("正在启动"), ACTIVE("受控中"), PAUSED("已暂停")
}

internal data class SessionState(
    val phase: Phase = Phase.IDLE,
    val peer: String = "",
    val fingerprint: String = "",
    val backend: String = "",
    val agent: String = "",
    val rememberCode: Boolean = false,
    val trusted: Boolean = false,
    val commands: Boolean = false,
    val rootState: String = "off",
    val rootCommand: String = "",
    val rootRequest: Long = 0L,
    val message: String = "",
    val id: Long = 0
)

class SessionService : Service() {
    companion object {
        const val CONNECT = "connect"
        const val APPROVE = "approve"
        const val REJECT = "reject"
        const val PAUSE = "pause"
        const val RESUME = "resume"
        const val STOP = "stop"
        const val ROOT_ALLOW = "root_allow"
        const val ROOT_DENY = "root_deny"
        const val ROOT_REVOKE = "root_revoke"
        private const val CHANNEL = "control"
        private const val REVIEW_CHANNEL = "root_review"
        private const val REVIEW_NOTICE = 2
        private val current = MutableStateFlow(SessionState())
        internal val state = current.asStateFlow()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var link: PhoneLink? = null
    private var request: PhoneLink.Control? = null
    private var savedPair: SavedPair? = null
    private var engine: ControlEngine? = null
    private var permissions: CommandAccess? = null
    private var rootTimeout: Job? = null
    private var bar: ControlBar? = null
    private var changing = false
    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = end("息屏已断开")
    }

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java)!!.createNotificationChannels(listOf(
            NotificationChannel(CHANNEL, "受控会话", NotificationManager.IMPORTANCE_LOW),
            NotificationChannel(REVIEW_CHANNEL, "Root 授权申请", NotificationManager.IMPORTANCE_HIGH)
        ))
        registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF))
        scope.launch {
            DriveAccessibilityService.connected.collect { enabled ->
                if (!enabled && current.value.backend == "accessibility") end("无障碍服务已关闭")
            }
        }
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val state = current.value
        if (intent?.action == CONNECT) {
            if (link == null) connect(intent)
        } else if (intent != null && intent.getLongExtra("id", -1L) == state.id) {
            when (intent.action) {
                APPROVE -> approve(intent.getBooleanExtra("overlay", false), intent.getBooleanExtra("trust", false))
                REJECT -> if (state.phase == Phase.PAIRED) {
                    val offer = request
                    standby()
                    scope.launch(Dispatchers.IO) { offer?.release() }
                }
                PAUSE -> if (state.phase == Phase.ACTIVE) toggle()
                RESUME -> if (state.phase == Phase.PAUSED) toggle()
                ROOT_ALLOW, ROOT_DENY, ROOT_REVOKE ->
                    rootDecision(intent.getLongExtra("rootRequest", 0L), intent.action)
                STOP -> end("已停止")
            }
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
        if (!Pairing.valid(code) || port !in 1..65535) {
            end("连接参数无效，请检查配对码和端口")
            return
        }
        val pairing = Pairing(code)
        val rememberCode = intent.getBooleanExtra("remember", false)
        val overlay = intent.getBooleanExtra("overlay", false)
        val name = intent.getStringExtra("name").orEmpty()
        val pair = SavedPair(code, name = name, host = address, port = port, passive = host == null)
        val connection = PhoneLink(host, port, pairing, backend, Build.MODEL, intent.getLongExtra("expiresAt", 0L))
        link = connection
        val initial = SessionState(
            if (host == null) Phase.LISTENING else Phase.DIALING,
            host?.let { "$it:$port" } ?: "端口 $port",
            pairing.fingerprint, backend, agent = pair.label, rememberCode = rememberCode, id = System.nanoTime(),
            commands = backend in listOf("root", "shizuku") && intent.getBooleanExtra("commands", false)
        )
        scope.launch {
            try {
                publish(initial)
                connection.run(
                    onPaired = { peer, permanentCode ->
                        val stored = if (rememberCode) {
                            try {
                                PairStore(applicationContext).online(pair, permanentCode)
                            } catch (e: IOException) {
                                throw IllegalStateException("无法保存配对记录，请重新配对", e)
                            }
                        } else null
                        withContext(Dispatchers.Main.immediate) {
                            if (link === connection) {
                                savedPair = stored
                                publish(initial.copy(phase = Phase.STANDBY, peer = peer,
                                    agent = stored?.label ?: pair.label, trusted = stored?.trusted == true,
                                    id = System.nanoTime()))
                            }
                        }
                    },
                    onControl = { offer ->
                        withContext(Dispatchers.Main.immediate) {
                            if (link === connection && offer.current()) {
                                request = offer
                                val waiting = current.value.copy(phase = Phase.PAIRED, id = System.nanoTime())
                                publish(waiting)
                                if (waiting.trusted) approve(overlay, true)
                            }
                        }
                    },
                    onRelease = { offer ->
                        withContext(Dispatchers.Main.immediate) { if (request === offer) standby() }
                    },
                    onRetry = { message ->
                        withContext(Dispatchers.Main.immediate) {
                            if (link === connection) {
                                clearControl()
                                publish(initial.copy(agent = current.value.agent, message = message, id = System.nanoTime()))
                            }
                        }
                    }
                )
            } catch (e: Exception) {
                if (link === connection) end(when (e) {
                    is BindException -> "端口不可用，请更换端口"
                    is ProtocolException, is IllegalStateException -> e.message ?: "配对失败，请重新扫码"
                    is SecurityException -> "前台服务未获授权"
                    is SSLException -> "证书校验失败，请核对配对码与系统时间"
                    else -> "连接异常，请检查配对码与 Bridge 版本"
                })
            }
        }
    }

    private fun unlocked() = getSystemService(PowerManager::class.java)!!.isInteractive &&
        !getSystemService(KeyguardManager::class.java)!!.isDeviceLocked

    private fun approve(overlay: Boolean, trust: Boolean) {
        val offer = request ?: return
        val paired = current.value
        if (paired.phase != Phase.PAIRED || !offer.current()) return
        if (!unlocked()) {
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
                // Give the confirmation activity time to leave the foreground.
                delay(350)
                if (request !== offer || !offer.current()) return@launch
                check(unlocked()) { "请解锁手机后重试" }
                if (overlay && Settings.canDrawOverlays(this@SessionService)) {
                    bar = ControlBar(this@SessionService,
                        { if (request === offer) toggle() },
                        { if (request === offer) end("已停止") },
                        {
                            val state = current.value
                            if (request === offer && state.rootState == "pending") {
                                try {
                                    startActivity(RootApprovalActivity.review(this@SessionService, state))
                                } catch (_: SecurityException) {
                                    Toast.makeText(this@SessionService, "请点按授权通知查看申请", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }).also { it.show() }
                }
                val access = CommandAccess(paired.backend, paired.commands)
                permissions = access
                val control = newEngine(offer, access)
                engine = control
                val pair = savedPair
                val ready = withContext(Dispatchers.IO) {
                    if (!offer.approve(control.capabilities, control::execute)) return@withContext false
                    if (pair != null && trust && !pair.trusted) PairStore(applicationContext).connected(pair, true)
                    true
                }
                if (!ready || request !== offer || !offer.current()) return@launch
                savedPair = pair?.copy(trusted = trust)
                publish(current.value.copy(phase = Phase.ACTIVE, trusted = savedPair?.trusted == true))
            } catch (e: Exception) {
                if (request === offer && offer.current()) end(e.message ?: "启动失败")
            }
        }
    }

    private fun newEngine(offer: PhoneLink.Control, access: CommandAccess) =
        ControlEngine(applicationContext, current.value.backend, access) { command ->
            // This callback originates on the socket worker. Do not retain an operation
            // to execute after verification, only its display text.
            scope.launch {
                if (request !== offer || !offer.current() || permissions !== access || access.state != "pending") {
                    return@launch
                }
                val id = access.requestId
                val pending = current.value.copy(rootState = "pending", rootCommand = command, rootRequest = id)
                if (current.value.phase == Phase.PAUSED || !unlocked()) {
                    current.value = pending
                    rootDecision(id, ROOT_DENY)
                    return@launch
                }
                // A command can arrive as soon as the worker sends ready.
                publish(pending.copy(phase = Phase.ACTIVE))
                rootTimeout = scope.launch {
                    delay(CommandAccess.remainingMs(id))
                    if (permissions === access && access.state == "pending") {
                        rootDecision(id, ROOT_DENY)
                        Toast.makeText(this@SessionService, "Root 验证已超时，本次受控不再申请", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

    private fun rootDecision(id: Long, action: String?) {
        val state = current.value
        val offer = request ?: return
        val access = permissions ?: return
        if (!offer.current() || state.backend != "root" || !state.commands || state.rootRequest != id) return
        if (action == ROOT_REVOKE) {
            if (!access.revoke(id)) return
            engine?.revokeRoot()
        } else {
            val allow = action == ROOT_ALLOW && state.phase == Phase.ACTIVE && unlocked() &&
                getSystemService(KeyguardManager::class.java)!!.isDeviceSecure
            if (!access.decide(id, allow)) return
        }
        rootTimeout?.cancel()
        rootTimeout = null
        publish(state.copy(rootState = access.state, rootCommand = ""))
        scope.launch(Dispatchers.IO) {
            try {
                offer.reportRoot(access.state)
            } catch (_: IOException) {
                withContext(Dispatchers.Main.immediate) {
                    if (request === offer) end("发送授权状态失败，已断开")
                }
            }
        }
    }

    private fun toggle() {
        val offer = request ?: return
        if (current.value.rootState == "pending") rootDecision(current.value.rootRequest, ROOT_DENY)
        val state = current.value
        if (!offer.current() || changing || state.phase !in listOf(Phase.ACTIVE, Phase.PAUSED)) return
        changing = true
        scope.launch {
            try {
                if (state.phase == Phase.ACTIVE) {
                    offer.blockRequests()
                    publish(state.copy(phase = Phase.PAUSED))
                    engine?.close()
                    engine = null
                    withContext(Dispatchers.IO) { offer.announcePause() }
                } else {
                    check(unlocked()) { "请解锁手机" }
                    val control = newEngine(offer, checkNotNull(permissions))
                    engine = control
                    // A request can arrive before resume() returns to the main thread.
                    publish(state.copy(phase = Phase.ACTIVE))
                    withContext(Dispatchers.IO) { offer.resume(control::execute) }
                }
            } catch (e: Exception) {
                if (request === offer && offer.current()) end(e.message ?: "连接已断开")
            } finally {
                if (request === offer) changing = false
            }
        }
    }

    private fun publish(state: SessionState) {
        val immutable = PendingIntent.FLAG_IMMUTABLE
        val pending = state.rootState == "pending"
        val open = if (pending) PendingIntent.getActivity(this, 0, RootApprovalActivity.review(this, state), immutable)
        else PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).setAction(SHOW_CONNECTION), immutable)
        fun action(name: String) = PendingIntent.getService(this, state.id.hashCode(),
            Intent(this, SessionService::class.java).setAction(name).putExtra("id", state.id), immutable)
        val detail = when (state.phase) {
            Phase.PAIRED -> "${state.agent} 请求操控，点按查看并确认"
            Phase.ACTIVE, Phase.PAUSED -> when (state.rootState) {
                "pending" -> "${state.agent} 申请高级 Root 命令，点按验证"
                "granted" -> "${state.agent} · 本次已允许高级 Root 命令"
                else -> state.peer
            }
            Phase.STANDBY -> "${state.agent} 已连接，等待操控申请"
            else -> state.message.ifBlank { state.peer }
        }
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_link)
            .setContentTitle("aDrive · ${state.phase.label}").setContentText(detail)
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .apply {
                if (pending) addAction(Notification.Action.Builder(null, "查看申请", open).build())
                else if (state.phase == Phase.ACTIVE) addAction(Notification.Action.Builder(null, "暂停", action(PAUSE)).build())
                if (state.phase == Phase.PAIRED && !state.trusted) {
                    addAction(Notification.Action.Builder(null, "拒绝", action(REJECT)).build())
                }
            }
            .addAction(Notification.Action.Builder(null, "断开", action(STOP)).build())
            .apply { if (Build.VERSION.SDK_INT >= 31) setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE) }
            .build()
        startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        val wasPending = current.value.rootState == "pending"
        current.value = state
        bar?.update(state.phase == Phase.PAUSED, pending)
        if (pending && !wasPending) {
            val notice = Notification.Builder(this, REVIEW_CHANNEL)
                .setSmallIcon(R.drawable.ic_shield)
                .setContentTitle("高级 Root 命令申请")
                .setContentText("${state.agent} · 点按核对命令并验证身份")
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setContentIntent(open)
                .setTimeoutAfter(CommandAccess.remainingMs(state.rootRequest).coerceAtLeast(1))
                .build()
            getSystemService(NotificationManager::class.java)!!.notify(REVIEW_NOTICE, notice)
        } else if (wasPending && !pending) {
            cancelReview()
        }
    }

    private fun cancelReview() {
        getSystemService(NotificationManager::class.java)!!.cancel(REVIEW_NOTICE)
    }

    private fun clearControl() {
        request?.blockRequests()
        request = null
        rootTimeout?.cancel()
        rootTimeout = null
        permissions?.close()
        permissions = null
        changing = false
        engine?.close()
        engine = null
        bar?.hide()
        bar = null
    }

    private fun standby() {
        clearControl()
        publish(current.value.copy(phase = Phase.STANDBY, trusted = savedPair?.trusted == true, id = System.nanoTime(),
            rootState = "off", rootCommand = "", rootRequest = 0L))
    }

    private fun end(message: String) {
        val old = link
        link = null
        savedPair = null
        clearControl()
        cancelReview()
        old?.close()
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
