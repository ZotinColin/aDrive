package io.github.wlyzqm.adrive.control

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** One bounded text result per operation, including both output streams. */
internal fun commandOutput(input: InputStream, limit: Int = 32 * 1024): Pair<String, Boolean> {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(4096)
    var truncated = false
    while (true) {
        val n = input.read(buffer)
        if (n == -1) break
        val keep = minOf(limit - output.size(), n)
        if (n > keep) truncated = true
        output.write(buffer, 0, keep)
    }
    return output.toString("UTF-8") to truncated
}

internal class DeviceRunner : Closeable {
    private val timer = Executors.newSingleThreadScheduledExecutor()
    private var child: Process? = null

    // Shizuku may itself be running as uid 0. A shell operation always uses uid 2000.
    // Only DeviceCommands may produce a program and its fixed-format operands.
    fun run(tokens: List<String>, elevated: Boolean, shellService: Boolean,
        rootAllowed: () -> Boolean = { false }): String {
        val command = DeviceCommands.arguments(tokens, elevated)
        val uid = if (elevated) 0 else 2000
        val direct = !elevated && shellService
        val marker = "adrive-uid-$uid"
        val argv = if (direct) command else {
            val guard = """[ "$(/system/bin/id -u)" = "$uid" ] || exit 125"""
            listOf("su", "-c", "$guard; echo $marker; exec " + command.joinToString(" "), uid.toString())
        }
        val process = synchronized(this) {
            check(!timer.isShutdown && child == null) { "命令已停止或仍在执行" }
            if (elevated) check(rootAllowed()) { "本次受控未获 Root 命令授权" }
            ProcessBuilder(argv).redirectErrorStream(true).start().also { child = it }
        }
        try {
            process.outputStream.close()
            val deadline = timer.schedule({ process.destroyForcibly(); process.inputStream.close() },
                15, TimeUnit.SECONDS)
            val (output, truncated) = process.inputStream.use { commandOutput(it) }
            val exit = process.waitFor()
            check(deadline.cancel(false)) { "命令超时，操作可能已执行" }
            if (!direct) check(output.startsWith("$marker\n")) {
                "无法验证目标身份，请检查 su 管理器是否支持指定 UID，操作结果请在手机上核实"
            }
            return JSONObject().put("executed", true).put("uid", uid).put("exitCode", exit)
                .put("output", if (direct) output else output.substringAfter('\n'))
                .put("truncated", truncated).toString()
        } finally {
            synchronized(this) {
                process.destroyForcibly()
                child = null
            }
        }
    }

    @Synchronized
    fun cancel() {
        child?.destroyForcibly()
    }

    @Synchronized
    override fun close() {
        timer.shutdownNow()
        cancel()
    }
}
