package io.github.wlyzqm.adrive

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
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

    @Test fun phoneInitiatesTcp() = session(phoneDials = true)

    @Test fun mcpInitiatesTcp() = session(phoneDials = false)

    // Only these two tests require Node and a built CLI. Each uses a disposable MCP identity.
    private fun session(phoneDials: Boolean) = runBlocking<Unit> {
        val cli = listOf(File("../mcp/dist/index.js"), File("mcp/dist/index.js")).firstOrNull { it.isFile }
        assumeTrue("跨端测试需先在 mcp 目录执行 npm ci 和 npm run build", cli != null)
        fun node(vararg args: String) = ProcessBuilder(
            "node", cli!!.absolutePath, "--state-dir", state.root.absolutePath, *args
        ).redirectError(ProcessBuilder.Redirect.INHERIT).start().also { process ->
            // A stalled stdio read cannot be interrupted by coroutine cancellation.
            thread(isDaemon = true, name = "MCP test timeout") {
                if (!process.waitFor(25, TimeUnit.SECONDS)) process.destroyForcibly()
            }
        }

        val pairingProcess = node("--pairing")
        assertEquals(0, pairingProcess.waitFor())
        val code = pairingProcess.inputStream.bufferedReader().use { it.readLine() } ?: error("未输出配对码")
        val host = "127.0.0.1"
        val port = ServerSocket(0).use { it.localPort }
        val link = PhoneLink(if (phoneDials) host else null, port, Pairing(code), "accessibility", "测试机")
        val paired = CompletableDeferred<String>()
        val disconnected = CompletableDeferred<Unit>()
        val phone = launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                link.run({ paired.complete(it) }, { disconnected.complete(Unit) })
            } catch (e: IOException) {
                if (!disconnected.isCompleted) throw e
            }
        }
        val server = node(if (phoneDials) "--listen" else "--connect", host, "--port", port.toString())
        try {
            if (!phoneDials) phone.start()
            val mcp = Mcp(server)
            if (phoneDials) {
                val wrongPin = (if (code.startsWith('A')) "B" else "A") + code.drop(1)
                val wrong = PhoneLink(host, port, Pairing(wrongPin), "accessibility", "测试机")
                try {
                    wrong.run({ error("接受了错误的证书指纹") }, {})
                    error("没有拒绝错误的证书指纹")
                } catch (_: SSLHandshakeException) {
                    assertEquals("disconnected", mcp.status().getString("state"))
                }
                phone.start()
            }
            assertEquals(host, withTimeout(10_000) { paired.await() })
            assertEquals("awaiting_confirmation", mcp.status().getString("state"))
            val tap = JSONObject().put("x", 123).put("y", 456)
            assertTrue(mcp.call("tap", tap).getBoolean("isError"))

            link.approve(listOf("tap")) { op, args ->
                JSONObject().put("data", args.put("op", op))
            }
            withTimeout(3_000) {
                while (mcp.status().getString("state") != "ready") delay(20)
            }
            assertEquals("测试机", mcp.status().getString("device"))
            val result = mcp.call("tap", tap)
            assertFalse(result.optBoolean("isError"))
            val data = result.data()
            assertEquals("tap", data.getString("op"))
            assertEquals(123, data.getInt("x"))
            assertEquals(456, data.getInt("y"))

            link.blockRequests()
            link.announcePause()
            withTimeout(3_000) {
                while (mcp.status().getString("state") != "paused") delay(20)
            }
            assertTrue(mcp.call("tap", tap).getBoolean("isError"))
            link.resume { _, _ -> JSONObject().put("data", JSONObject().put("resumed", true)) }
            withTimeout(3_000) {
                while (mcp.status().getString("state") != "ready") delay(20)
            }
            assertTrue(mcp.call("tap", tap).data().getBoolean("resumed"))
            mcp.call("disconnect")
            withTimeout(3_000) { disconnected.await() }
            assertEquals("disconnected", mcp.status().getString("state"))
            assertTrue(mcp.call("tap", tap).getBoolean("isError"))
        } finally {
            link.close()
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
    }
}

private fun JSONObject.data() = JSONObject(getJSONArray("content").getJSONObject(0).getString("text"))
