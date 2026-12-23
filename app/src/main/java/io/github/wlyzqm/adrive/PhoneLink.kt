package io.github.wlyzqm.adrive

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.net.BindException
import java.net.InetSocketAddress
import java.net.ProtocolException
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

internal class Pairing(val code: String) : X509TrustManager {
    private val pin: ByteArray
    val token: String
    val fingerprint: String

    init {
        require(valid(code)) { "配对码格式不正确" }
        pin = Base64.getUrlDecoder().decode(code.substringBefore('.'))
        token = code.substringAfter('.')
        fingerprint = pin.take(6).joinToString(":") { "%02X".format(it) }
    }

    override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
        throw CertificateException("无需客户端证书")
    }

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        val cert = chain.firstOrNull() ?: throw CertificateException("缺少 Bridge 证书")
        val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
        if (!MessageDigest.isEqual(pin, digest.copyOf(16))) throw CertificateException("Bridge 证书与配对码不符")
        cert.checkValidity()
    }

    companion object {
        private val format = Regex("[A-Za-z0-9_-]{21}[AQgw]\\.[A-Za-z0-9_-]{21}[AQgw]")
        fun valid(code: String) = format.matches(code)
    }
}

internal fun readPacket(input: BufferedInputStream): JSONObject {
    val buffer = ByteArrayOutputStream()
    while (buffer.size() < 32 * 1024) {
        when (val byte = input.read()) {
            -1 -> throw EOFException("连接已断开")
            10 -> return JSONObject(buffer.toString("UTF-8"))
            else -> buffer.write(byte)
        }
    }
    throw IOException("请求过长")
}

// Both TCP directions use a pinned TLS client on the phone. Credentials are sent
// only after the Bridge certificate has been checked.
internal class PhoneLink(
    private val host: String?,
    private val port: Int,
    private var pairing: Pairing,
    private val backend: String,
    private val device: String,
    private var expiresAt: Long = 0
) : Closeable {
    private val stopped = CompletableDeferred<Unit>()
    private val control = AtomicReference<Control?>(null)
    private val writeLock = Any()
    @Volatile private var listener: ServerSocket? = null
    @Volatile private var socket: Socket? = null

    private fun remaining(limit: Int): Int {
        if (expiresAt == 0L) return limit
        val millis = expiresAt - System.currentTimeMillis()
        if (millis <= 0) throw ProtocolException("配对码已过期，请重新扫码")
        return minOf(millis, limit.toLong()).toInt()
    }

    suspend fun run(
        onPaired: suspend (peer: String, code: String) -> Unit,
        onControl: suspend (Control) -> Unit,
        onRelease: suspend (Control) -> Unit,
        onRetry: suspend (String) -> Unit
    ) = withContext(Dispatchers.IO) {
        var backoff = 1000
        while (!stopped.isCompleted) {
            var online = false
            try {
                val secure = open()
                val input = BufferedInputStream(secure.inputStream)
                secure.soTimeout = remaining(8_000)
                send(secure, JSONObject().put("type", "hello").put("version", 2).put("token", pairing.token)
                    .put("device", device).put("backend", backend))
                val reply = readPacket(input)
                if (reply.optString("type") in setOf("error", "rejected")) {
                    throw ProtocolException("配对码无效或已过期，请重新扫码")
                }
                if (reply.optString("type") != "paired" || reply.optInt("version") != 2) {
                    throw ProtocolException("协议版本不匹配，请更新 aDrive Bridge")
                }
                if (reply.has("token")) {
                    val code = pairing.code.substringBefore('.') + "." + reply.getString("token")
                    if (!Pairing.valid(code) || code == pairing.code) throw ProtocolException("无效的配对凭据")
                    pairing = Pairing(code)
                    expiresAt = 0
                } else if (expiresAt != 0L) throw ProtocolException("未收到长期配对凭据，请重新扫码")
                online = true
                secure.soTimeout = 45_000
                onPaired(secure.inetAddress.hostAddress.orEmpty(), pairing.code)
                listen(secure, input, onControl, onRelease)
            } catch (e: IOException) {
                if (stopped.isCompleted) break
                if (e is BindException || e is ProtocolException) throw e
                val badCertificate = e is SSLHandshakeException &&
                    generateSequence<Throwable>(e) { it.cause }.any { it is CertificateException }
                if (badCertificate && host != null) throw e
                val message = when {
                    online -> "连接中断，正在重连"
                    badCertificate -> "对端证书不匹配，请核对配对码"
                    host == null -> "等待 Bridge 连接"
                    else -> "Bridge 暂不可达，正在重试"
                }
                onRetry(message)
            } finally {
                closeTransport()
            }
            if (online) backoff = 1000
            withTimeoutOrNull(remaining(backoff).toLong()) { stopped.await() }
            backoff = minOf(8000, backoff * 2)
        }
    }

    private fun open(): SSLSocket {
        val tcp = if (host == null) {
            val server = ServerSocket()
            listener = server
            server.reuseAddress = true
            server.bind(InetSocketAddress(port))
            server.soTimeout = remaining(Int.MAX_VALUE)
            if (stopped.isCompleted) throw IOException()
            server.use { it.accept() }
        } else Socket()
        socket = tcp
        if (stopped.isCompleted) throw IOException()
        if (host != null) tcp.connect(InetSocketAddress(host, port), remaining(8_000))
        tcp.soTimeout = remaining(8_000)
        tcp.tcpNoDelay = true
        val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(pairing), null) }
        val peer = tcp.inetAddress.hostAddress
        return (tls.socketFactory.createSocket(tcp, peer, tcp.port, true) as SSLSocket).apply {
            useClientMode = true
            enabledProtocols = arrayOf("TLSv1.3", "TLSv1.2")
            startHandshake()
        }
    }

    // An offer is scoped to one TLS connection and one control request. Neither
    // a delayed UI confirmation nor a stale handler can authorize a later offer.
    inner class Control(private val transport: SSLSocket, val id: String) {
        private val busy = AtomicBoolean()
        @Volatile private var execute: ((String, JSONObject) -> JSONObject)? = null
        @Volatile private var generation = 0L
        @Volatile private var paused = false

        fun current() = control.get() === this && !stopped.isCompleted

        fun approve(capabilities: List<String>, handler: (String, JSONObject) -> JSONObject): Boolean =
            synchronized(writeLock) {
                if (!current() || paused || execute != null) return@synchronized false
                send(transport, JSONObject().put("type", "ready").put("id", id)
                    .put("capabilities", JSONArray(capabilities)))
                execute = handler
                true
            }

        fun blockRequests() {
            paused = true
            generation++
        }

        fun announcePause() = synchronized(writeLock) {
            if (current()) send(transport, JSONObject().put("type", "paused"))
        }

        fun reportRoot(state: String) = synchronized(writeLock) {
            if (current()) send(transport, JSONObject().put("type", "root_status").put("id", id)
                .put("state", state))
        }

        fun resume(handler: (String, JSONObject) -> JSONObject) = synchronized(writeLock) {
            if (current() && paused) {
                execute = handler
                paused = false
                send(transport, JSONObject().put("type", "resumed"))
            }
        }

        fun release() {
            if (!control.compareAndSet(this, null)) return
            execute = null
            try {
                send(transport, JSONObject().put("type", "standby").put("id", id))
            } catch (_: IOException) {
                runCatching { transport.close() }
            }
        }

        // Capture the handler and pause generation before dispatching work.
        fun task(request: JSONObject): () -> Unit {
            val epoch = generation
            val handler = synchronized(writeLock) { execute }
            if (handler == null || !busy.compareAndSet(false, true)) throw ProtocolException("未授权或重复的操作")
            return {
                try {
                    var result = try {
                        check(current() && !paused && epoch == generation) { "操控已暂停或结束" }
                        handler(request.getString("op"), request.getJSONObject("args")).put("ok", true)
                    } catch (e: Exception) {
                        JSONObject().put("ok", false).put("error", e.message ?: "操作失败")
                    }
                    synchronized(writeLock) {
                        if (paused || epoch != generation) {
                            result = JSONObject().put("ok", false).put("error", "手机已暂停，操作可能已执行，请恢复后核对")
                        }
                        if (current()) send(transport, result.put("type", "result").put("id", request.getString("id")))
                        busy.set(false)
                    }
                } catch (_: Exception) {
                    runCatching { transport.close() }
                }
            }
        }
    }

    private suspend fun listen(
        secure: SSLSocket, input: BufferedInputStream,
        onControl: suspend (Control) -> Unit, onRelease: suspend (Control) -> Unit
    ) = coroutineScope {
        val heartbeat = launch {
            try {
                while (true) {
                    delay(15_000)
                    send(secure, JSONObject().put("type", "ping"))
                }
            } catch (_: IOException) {
                secure.close()
            }
        }
        try {
            while (!stopped.isCompleted) {
                val packet = readPacket(input)
                when (packet.getString("type")) {
                    "pong" -> continue
                    "control" -> {
                        val id = packet.getString("id")
                        if (id.length !in 1..128) throw ProtocolException("无效的受控申请")
                        val offer = Control(secure, id)
                        if (!control.compareAndSet(null, offer)) throw ProtocolException("重复的受控申请")
                        onControl(offer)
                    }
                    "release" -> {
                        val offer = control.get() ?: continue
                        if (offer.id == packet.getString("id")) {
                            offer.blockRequests()
                            onRelease(offer)
                            offer.release()
                        }
                    }
                    "request" -> {
                        val task = control.get()?.task(packet) ?: throw ProtocolException("手机尚未授权")
                        launch { task() }
                    }
                    else -> throw ProtocolException("无法识别的消息")
                }
            }
        } finally {
            heartbeat.cancel()
            val old = control.getAndSet(null)
            runCatching { secure.close() }
            // Release the engine before coroutineScope waits for a running gesture.
            if (old != null && !stopped.isCompleted) onRelease(old)
        }
    }

    private fun send(transport: SSLSocket, packet: JSONObject) = synchronized(writeLock) {
        val stream = transport.outputStream
        stream.write((packet.toString() + "\n").toByteArray(Charsets.UTF_8))
        stream.flush()
    }

    private fun closeTransport() {
        control.set(null)
        runCatching { listener?.close() }
        runCatching { socket?.close() }
    }

    override fun close() {
        stopped.complete(Unit)
        closeTransport()
    }
}
