package io.github.wlyzqm.adrive

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

internal class Pairing(code: String) : X509TrustManager {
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
        val cert = chain.firstOrNull() ?: throw CertificateException("缺少 MCP 证书")
        val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
        if (!MessageDigest.isEqual(pin, digest.copyOf(16))) throw CertificateException("MCP 证书与配对码不符")
        cert.checkValidity()
    }

    companion object {
        private val format = Regex("[A-Za-z0-9_-]{21}[AQgw]\\.[A-Za-z0-9_-]{21}[AQgw]")
        fun valid(code: String) = format.matches(code)
    }
}

// TCP direction may change. The phone is always the TLS client and checks the pin
// before disclosing the token, even when the MCP host initiated the connection.
internal class PhoneLink(
    private val host: String?,
    private val port: Int,
    private val pairing: Pairing,
    private val backend: String,
    private val device: String
) : Closeable {
    private val closed = AtomicBoolean()
    private val busy = AtomicBoolean()
    private val writeLock = Any()
    @Volatile private var listener: ServerSocket? = null
    @Volatile private var socket: Socket? = null
    @Volatile private var output: OutputStream? = null
    @Volatile private var execute: ((String, JSONObject) -> JSONObject)? = null
    @Volatile private var paused = false
    @Volatile private var generation = 0L

    suspend fun run(onPaired: (String) -> Unit, onDisconnect: () -> Unit) = withContext(Dispatchers.IO) {
        val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(pairing), null) }
        val server = if (host == null) ServerSocket().also {
            listener = it
            it.reuseAddress = true
            it.bind(InetSocketAddress(port))
        } else null
        try {
            while (!closed.get()) {
                val tcp = server?.accept() ?: Socket()
                socket = tcp
                if (closed.get()) break
                if (host != null) tcp.connect(InetSocketAddress(host, port), 8_000)
                tcp.soTimeout = 8_000
                tcp.tcpNoDelay = true
                val secure = try {
                    val peer = tcp.inetAddress.hostAddress
                    (tls.socketFactory.createSocket(tcp, peer, tcp.port, true) as SSLSocket).apply {
                        useClientMode = true
                        enabledProtocols = arrayOf("TLSv1.3", "TLSv1.2")
                        startHandshake()
                    }
                } catch (e: IOException) {
                    tcp.close()
                    if (server != null && !closed.get()) continue // Ignore unrelated inbound traffic.
                    throw e
                }
                server?.close()
                secure.use {
                    val input = BufferedInputStream(it.inputStream)
                    output = it.outputStream
                    send(JSONObject().put("type", "hello").put("version", 1).put("token", pairing.token)
                        .put("device", device).put("backend", backend))
                    check(readPacket(input).getString("type") == "paired") { "配对失败，请核对配对码" }
                    it.soTimeout = 45_000
                    onPaired(tcp.inetAddress.hostAddress.orEmpty())
                    listen(input, onDisconnect)
                }
                break
            }
        } finally {
            server?.close()
            socket?.close()
            close()
        }
    }

    fun approve(capabilities: List<String>, handler: (String, JSONObject) -> JSONObject) {
        synchronized(writeLock) {
            check(!closed.get() && execute == null)
            send(JSONObject().put("type", "ready").put("capabilities", JSONArray(capabilities)))
            execute = handler
        }
    }

    // Close the local gate before a potentially slow network write. A new engine
    // on resume invalidates every screenshot and pending command from before pause.
    fun blockRequests() {
        paused = true
        generation++
    }

    fun announcePause() = send(JSONObject().put("type", "paused"))

    fun resume(handler: (String, JSONObject) -> JSONObject) = synchronized(writeLock) {
        check(paused && !closed.get())
        execute = handler
        paused = false
        send(JSONObject().put("type", "resumed"))
    }

    private suspend fun listen(input: BufferedInputStream, onDisconnect: () -> Unit) = coroutineScope {
        val heartbeat = launch {
            try {
                while (true) {
                    delay(15_000)
                    send(JSONObject().put("type", "ping"))
                }
            } catch (e: IOException) {
                close()
            }
        }
        try {
            while (!closed.get()) {
                val request = readPacket(input)
                when (request.getString("type")) {
                    "pong" -> continue
                    "request" -> {
                        val epoch = generation
                        val handler = synchronized(writeLock) { execute }
                        check(handler != null) { "手机尚未授权" }
                        check(busy.compareAndSet(false, true)) { "指令重叠" }
                        launch {
                            try {
                                val id = request.getString("id")
                                var result = try {
                                    check(!closed.get())
                                    check(!paused && epoch == generation) { "手机已暂停操控" }
                                    handler(request.getString("op"), request.getJSONObject("args")).put("ok", true)
                                } catch (e: Exception) {
                                    JSONObject().put("ok", false).put("error", e.message ?: "操作失败")
                                }
                                synchronized(writeLock) {
                                    if (paused || epoch != generation) {
                                        result = JSONObject().put("ok", false)
                                            .put("error", "手机已暂停，操作可能已执行，请恢复后核对")
                                    }
                                    if (!closed.get()) send(result.put("type", "result").put("id", id))
                                    busy.set(false)
                                }
                            } catch (e: Exception) {
                                close()
                            }
                        }
                    }
                    else -> throw IOException("无法识别的消息")
                }
            }
        } finally {
            heartbeat.cancel()
            close()
            onDisconnect()
        }
    }

    private fun send(packet: JSONObject) = synchronized(writeLock) {
        val stream = checkNotNull(output)
        stream.write((packet.toString() + "\n").toByteArray(Charsets.UTF_8))
        stream.flush()
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            execute = null
            listener?.close()
            socket?.close()
        }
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
