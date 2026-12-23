package io.github.wlyzqm.adrive.control

internal val packagePattern = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")

/**
 * The privileged process must validate all parameters again, including Binder calls.
 * Every emitted token is safe as a single word for both ProcessBuilder and su -c.
 */
internal object Commands {
    private val text = Regex("[A-Za-z0-9 ._@+,:/\\-]{1,1024}")
    private val keys = mapOf("back" to 4, "home" to 3, "recents" to 187, "enter" to 66, "delete" to 67)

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
            val pkg = params.single()
            require(pkg.length <= 255 && packagePattern.matches(pkg)) { "包名无效" }
            listOf("/system/bin/am", "start", "--user", "current", "-a", "android.intent.action.MAIN",
                "-c", "android.intent.category.LAUNCHER", "-p", pkg)
        }
        else -> error("不支持的指令")
    }
}
