package io.github.wlyzqm.adrive.control

internal val packagePattern = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")

/**
 * The privileged process must validate all parameters again, including Binder calls.
 * Every emitted token is safe as a single word for both ProcessBuilder and su -c.
 */
internal object Commands {
    private val activityName = Regex("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)*")

    fun validActivity(name: String) = name.length in 1..512 && activityName.matches(name)
    private val text = Regex("[A-Za-z0-9 ._@+,:/\\-]{1,1024}")
    private val keys = mapOf("back" to 4, "home" to 3, "recents" to 187, "enter" to 66, "delete" to 67)

    // Some am builds print an error even with exit code 0. Returning an existing
    // task to the foreground also prints a warning, but is a successful launch.
    fun launchFailure(exitCode: Int, output: String): String? {
        val message = output.lowercase()
        val reason = when {
            "unable to resolve" in message || "error type 3" in message ||
                ("activity class" in message && "does not exist" in message) ->
                "未找到桌面入口，请核对包名及当前用户下的安装和启用状态"
            "permission denial" in message || "permission denied" in message ||
                "do not have permission" in message || "securityexception:" in message ->
                "系统拒绝启动该应用，请检查应用启动权限或系统限制"
            exitCode != 0 || message.lineSequence().any {
                it.startsWith("error:") || it.startsWith("exception") || it.startsWith("security exception:")
            } || "current activity is being kept" in message || "should be handled by the caller" in message ->
                "无法确认应用已启动，请用 adrive_inspect 或截图核对前台应用"
            else -> return null
        }
        return "$reason（退出码 $exitCode）"
    }

    fun arguments(op: String, params: Array<out String>): List<String> = when (op) {
        "screenshot" -> listOf("/system/bin/screencap", "-p")
        "inspect" -> listOf("/system/bin/dumpsys", "window", "displays")
        "swipe" -> {
            require(params.size == 5)
            val points = params.mapIndexed { i, token ->
                val n = token.toInt()
                require(if (i == 4) n in 1..5000 else n in 0..65535)
                n.toString()
            }
            listOf("/system/bin/input", "swipe") + points
        }
        "key" -> {
            val code = keys[params.single()] ?: error("不支持的按键")
            listOf("/system/bin/input", "keyevent", code.toString())
        }
        "text" -> {
            val message = params.single()
            require(text.matches(message)) { "此模式只支持英文、数字、空格及 ._@+,:/-，请用无障碍输入中文" }
            listOf("/system/bin/input", "text", message.replace(" ", "%s"))
        }
        "launch" -> {
            require(params.size in 1..2)
            val pkg = params.first()
            require(pkg.length <= 255 && packagePattern.matches(pkg)) { "包名无效" }
            val target = if (params.size == 2) {
                val activity = params[1]
                require(validActivity(activity)) { "桌面入口无效" }
                listOf("-n", "$pkg/$activity")
            } else listOf("-p", pkg)
            listOf("/system/bin/am", "start", "--user", "current", "-a", "android.intent.action.MAIN",
                "-c", "android.intent.category.LAUNCHER") + target
        }
        else -> error("不支持的指令")
    }
}
