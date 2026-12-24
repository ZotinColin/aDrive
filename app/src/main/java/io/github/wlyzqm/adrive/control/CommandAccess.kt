package io.github.wlyzqm.adrive.control

import org.json.JSONObject

/** Created on approval of one control request. Never put this in PairStore or preferences. */
internal class CommandAccess(backend: String, enabled: Boolean, private val clock: () -> Long = System::nanoTime) {
    companion object {
        const val TIMEOUT_MS = 60_000L

        fun remainingMs(requestId: Long, now: Long = System.nanoTime()): Long {
            val elapsed = now - requestId
            return if (elapsed < 0) 0 else (TIMEOUT_MS - elapsed / 1_000_000L).coerceAtLeast(0)
        }
    }
    val capabilities = when {
        !enabled -> emptyList()
        backend == "root" -> listOf("command", "root_command")
        backend == "shizuku" -> listOf("command")
        else -> emptyList()
    }

    @Volatile var state = "off"
        private set
    @Volatile var requestId = 0L
        private set
    @Volatile private var closed = false

    fun checkInteractive() {
        check(!closed) { "受控会话已结束" }
        check(state != "pending") { "等待手机验证，所有远程操作已暂停" }
    }

    // Return false only for a fresh prompt. The triggering command is never queued.
    @Synchronized
    fun authorize(elevated: Boolean): Boolean {
        checkInteractive()
        check("command" in capabilities) { "设备命令未开启" }
        if (!elevated) return true
        check("root_command" in capabilities) { "当前模式不允许高级命令" }
        if (state == "granted") return true
        check(state == "off") { "本次受控已拒绝或收回 Root 权限" }
        requestId = clock()
        state = "pending"
        return false
    }

    @Synchronized
    fun decide(id: Long, allow: Boolean): Boolean {
        if (closed || requestId != id || state != "pending") return false
        state = if (allow && remainingMs(requestId, clock()) > 0) "granted" else "denied"
        return true
    }

    @Synchronized
    fun revoke(id: Long): Boolean {
        if (closed || requestId != id || state != "granted") return false
        state = "denied"
        return true
    }

    @Synchronized
    fun close() {
        closed = true
        state = "off"
        requestId = 0L
    }
}

internal class DeviceInvocation(args: JSONObject) {
    val tokens: List<String>
    val elevated: Boolean

    init {
        require(args.keys().asSequence().all { it == "argv" || it == "privilege" }) { "未知命令参数" }
        elevated = when (if (args.has("privilege")) args.get("privilege") else "shell") {
            "shell" -> false
            "root" -> true
            else -> error("命令权限无效")
        }
        val argv = args.getJSONArray("argv")
        require(argv.length() in 1..12) { "参数个数无效" }
        tokens = List(argv.length()) { argv.get(it) as? String ?: error("命令参数必须是字符串") }
        DeviceCommands.arguments(tokens, elevated)
    }
}
