package io.github.wlyzqm.adrive

import io.github.wlyzqm.adrive.control.CommandAccess
import io.github.wlyzqm.adrive.control.DeviceInvocation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.net.ProtocolException
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException
import kotlin.concurrent.thread

class PhoneLinkTest {
    @get:Rule val state = TemporaryFolder()

    @Test fun pairingRequiresTwoCanonicalBase64UrlValues() {
        val pin = "AAECAwQFBgcICQoLDA0ODw"
        val token = "A".repeat(22)
        val pairing = Pairing("$pin.$token")
        assertEquals("00:01:02:03:04:05", pairing.fingerprint)
        assertEquals(token, pairing.token)
        for (invalid in listOf(pin, "$pin.$token=", "$pin.$token.", "$pin.${token.dropLast(1)}B")) {
            assertThrows(IllegalArgumentException::class.java) { Pairing(invalid) }
        }
    }

    @Test fun packetsPreserveUtf8AndRequireBoundedLines() {
        val input = "{\"device\":\"测试机\"}\n{\"type\":\"pong\"}\n{}".byteInputStream().buffered()
        assertEquals("测试机", readPacket(input).getString("device"))
        assertEquals("pong", readPacket(input).getString("type"))
        assertThrows(EOFException::class.java) { readPacket(input) }
        val oversized = (" ".repeat(32 * 1024) + "{}\n").byteInputStream().buffered()
        assertThrows(IOException::class.java) { readPacket(oversized) }
    }

    @Test fun expiredInvitationStopsBeforeWaitingForAConnection() {
        val code = "A".repeat(22) + "." + "A".repeat(22)
        val link = PhoneLink(null, 0, Pairing(code), "accessibility", "测试机", 1L)
        assertThrows(ProtocolException::class.java) {
            runBlocking { link.run({ _, _ -> error("过期凭据不能连接") }, {}, {}, {}) }
        }
    }

    @Test fun closingWhileWaitingStopsRetries() = runBlocking<Unit> {
        val code = "A".repeat(22) + "." + "A".repeat(22)
        val port = ServerSocket(0).use { it.localPort }
        val link = PhoneLink("127.0.0.1", port, Pairing(code), "accessibility", "测试机")
        val retry = CompletableDeferred<Unit>()
        val phone = launch {
            link.run({ _, _ -> error("不应连接") }, {}, {}, { retry.complete(Unit) })
        }
        try {
            withTimeout(3_000) { retry.await() }
        } finally {
            link.close()
        }
        withTimeout(2_000) { phone.join() }
    }

    @Test fun phoneInitiatesTcp() = session(phoneDials = true)

    @Test fun bridgeInitiatesTcp() = session(phoneDials = false)

    // Both directions use a disposable real Bridge, with mocked phone actions.
    private fun session(phoneDials: Boolean) = runBlocking<Unit> {
        val cli = listOf(File("../mcp/dist/index.js"), File("mcp/dist/index.js")).firstOrNull { it.isFile }
        assumeTrue("跨端测试需先在 mcp 目录执行 npm ci 和 npm run build", cli != null)
        fun node(vararg args: String) = ProcessBuilder(
            "node", cli!!.absolutePath, *args, "--state-dir", state.root.absolutePath
        ).redirectError(ProcessBuilder.Redirect.INHERIT).start().also { process ->
            thread(isDaemon = true, name = "MCP test timeout") {
                if (!process.waitFor(25, TimeUnit.SECONDS)) process.destroyForcibly()
            }
        }

        val pairingProcess = node("--pairing")
        assertEquals(0, pairingProcess.waitFor())
        val code = pairingProcess.inputStream.bufferedReader().use { it.readLine() } ?: error("未输出配对码")
        val host = "127.0.0.1"
        val port = ServerSocket(0).use { it.localPort }
        fun startBridge() = node("direct", if (phoneDials) "--listen" else "--connect", host, "--port", port.toString())
        var server = startBridge()
        try {
            val mcp = Mcp(server)
            if (phoneDials) {
                val wrongPin = (if (code.startsWith('A')) "B" else "A") + code.drop(1)
                val wrong = PhoneLink(host, port, Pairing(wrongPin), "accessibility", "测试机")
                try {
                    wrong.run({ _, _ -> error("接受了错误的证书指纹") }, {}, {}, { error("证书不匹配不应自动重试") })
                    error("没有拒绝错误的证书指纹")
                } catch (_: SSLHandshakeException) {
                    assertEquals("disconnected", mcp.status().getString("state"))
                }
            }
            val invitation = if (phoneDials) mcp.call("pairing", JSONObject().put("format", "text")).data() else null
            val link = PhoneLink(if (phoneDials) host else null, port,
                Pairing(invitation?.getString("code") ?: code), if (phoneDials) "accessibility" else "root", "测试机",
                invitation?.getLong("expiresAt") ?: 0L)
            try {
                val online = Channel<String>(Channel.UNLIMITED)
                val offers = Channel<PhoneLink.Control>(Channel.UNLIMITED)
                val releases = Channel<PhoneLink.Control>(Channel.UNLIMITED)
                val retry = CompletableDeferred<Unit>()
                val phone = launch(Dispatchers.IO) {
                    link.run({ peer, permanent ->
                        assertEquals(host, peer)
                        online.send(permanent)
                    }, { offers.send(it) }, { releases.send(it) }, { retry.complete(Unit) })
                }
                assertTrue(withTimeout(10_000) { online.receive() } == code)
                assertEquals("standby", mcp.status().getString("state"))
                val tap = JSONObject().put("x", 123).put("y", 456)
                assertTrue(mcp.call("tap", tap).getBoolean("isError"))

                suspend fun offer(): PhoneLink.Control {
                    assertEquals("awaiting_confirmation", mcp.call("request_control").data().getString("state"))
                    return withTimeout(3_000) { offers.receive() }
                }

                val rejected = offer()
                assertTrue(mcp.call("tap", tap).getBoolean("isError"))
                rejected.release()
                mcp.await("standby")
                if (!phoneDials) {
                    // Real TLS/stdio exchange. Substitute a harmless test result for the Android process.
                    val access = CommandAccess("root", true)
                    val elevated = offer()
                    assertTrue(elevated.approve(access.capabilities) { op, args ->
                        check(op == "command")
                        val run = access.authorize(DeviceInvocation(args).elevated)
                        val response = JSONObject().put("executed", run)
                        if (!run) response.put("state", "awaiting_root")
                        JSONObject().put("data", response)
                    })
                    mcp.await("ready")
                    val args = JSONObject("""{"argv":["id","-u"],"privilege":"root"}""")
                    assertFalse(mcp.call("command", args).data().getBoolean("executed"))
                    assertEquals("pending", mcp.status().getString("rootState"))
                    assertTrue(access.decide(access.requestId, true))
                    elevated.reportRoot(access.state)
                    withTimeout(3_000) {
                        while (mcp.status().getString("rootState") != "granted") delay(20)
                    }
                    repeat(2) { assertTrue(mcp.call("command", args).data().getBoolean("executed")) }
                    mcp.call("disconnect")
                    assertTrue(withTimeout(3_000) { releases.receive() } === elevated)
                    mcp.await("standby")
                    access.close()
                    assertFalse(mcp.status().has("rootState"))
                }
                val active = offer()
                assertFalse(rejected.approve(listOf("tap")) { _, _ -> error("过期授权") })
                assertTrue(active.approve(listOf("tap")) { op, args ->
                    JSONObject().put("data", args.put("op", op))
                })
                mcp.await("ready")
                assertEquals("测试机", mcp.status().getString("device"))
                val result = mcp.call("tap", tap)
                assertFalse(result.optBoolean("isError"))
                val data = result.data()
                assertEquals("tap", data.getString("op"))
                assertEquals(123, data.getInt("x"))
                assertEquals(456, data.getInt("y"))

                active.blockRequests()
                active.announcePause()
                mcp.await("paused")
                assertTrue(mcp.call("tap", tap).getBoolean("isError"))
                active.resume { _, _ -> JSONObject().put("data", JSONObject().put("resumed", true)) }
                mcp.await("ready")
                assertTrue(mcp.call("tap", tap).data().getBoolean("resumed"))
                mcp.call("disconnect")
                assertTrue(withTimeout(3_000) { releases.receive() } === active)
                mcp.await("standby")
                assertTrue(mcp.call("tap", tap).getBoolean("isError"))

                if (phoneDials) {
                    val old = offer()
                    assertTrue(old.approve(listOf("tap")) { _, _ -> error("重连后不应再执行") })
                    mcp.await("ready")
                    server.destroyForcibly().waitFor()
                    withTimeout(3_000) { retry.await() }
                    assertFalse(old.current())
                    server = startBridge()
                    val restarted = Mcp(server)
                    assertTrue(withTimeout(10_000) { online.receive() } == code)
                    restarted.await("standby")
                    assertTrue(restarted.call("tap", tap).getBoolean("isError"))
                }
                link.close()
                withTimeout(3_000) { phone.join() }
            } finally {
                link.close()
            }
        } finally {
            server.destroyForcibly().waitFor()
        }
    }

    private class Mcp(process: Process) {
        private val input = process.inputStream.bufferedReader()
        private val output = process.outputStream.bufferedWriter()
        private var id = 0

        init {
            request("initialize", JSONObject().put("protocolVersion", "2025-06-18")
                .put("capabilities", JSONObject())
                .put("clientInfo", JSONObject().put("name", "phone-link-test").put("version", "1")))
            output.write("""{"jsonrpc":"2.0","method":"notifications/initialized"}""" + "\n")
            output.flush()
        }

        private fun request(method: String, params: JSONObject): JSONObject {
            val request = JSONObject().put("jsonrpc", "2.0").put("id", ++id)
                .put("method", method).put("params", params)
            output.write("$request\n")
            output.flush()
            val response = JSONObject(input.readLine() ?: error("MCP 进程已退出"))
            assertEquals(id, response.getInt("id"))
            return response.getJSONObject("result")
        }

        fun call(tool: String, args: JSONObject = JSONObject()) = request(
            "tools/call", JSONObject().put("name", "adrive_$tool").put("arguments", args)
        )

        fun status() = call("status").data()
        suspend fun await(state: String) = withTimeout(3_000) {
            while (status().getString("state") != state) delay(20)
        }
    }
}

private fun JSONObject.data() = JSONObject(getJSONArray("content").getJSONObject(0).getString("text"))
