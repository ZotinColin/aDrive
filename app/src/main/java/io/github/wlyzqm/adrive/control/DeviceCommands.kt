package io.github.wlyzqm.adrive.control

import io.github.wlyzqm.adrive.BuildConfig

/** Validate the entire argument vector again at the privileged execution boundary. */
internal object DeviceCommands {
    private val tokenPattern = Regex("[A-Za-z0-9_./:-]{1,255}")
    private val properties = setOf(
        "ro.product.brand", "ro.product.manufacturer", "ro.product.model", "ro.product.device",
        "ro.product.cpu.abi", "ro.product.cpu.abilist", "ro.build.version.release",
        "ro.build.version.sdk", "ro.build.version.security_patch"
    )
    private val queries = setOf(
        listOf("id"), listOf("id", "-u"), listOf("uptime"),
        listOf("df", "-h", "/data"), listOf("df", "-h", "/system"),
        listOf("wm", "size"), listOf("wm", "density"),
        listOf("dumpsys", "battery"), listOf("dumpsys", "meminfo"), listOf("dumpsys", "cpuinfo")
    )
    private val packageQueries = setOf(
        listOf("dumpsys", "meminfo"), listOf("dumpsys", "package"), listOf("pm", "path")
    )
    private val listPackages = listOf("pm", "list", "packages")
    private val filters = setOf("-3", "-s", "-e", "-d")
    private val compile = listOf("cmd", "package", "compile", "-m", "speed-profile", "-f")
    private val stop = listOf("am", "force-stop")

    private fun isPackage(value: String) = value.length <= 255 && packagePattern.matches(value)

    /** The caller must verify that this package belongs to an installed third-party app. */
    fun thirdPartyTarget(tokens: List<String>): String? {
        if (tokens.size != stop.size + 1 && tokens.size != compile.size + 1) return null
        return when (tokens.dropLast(1)) {
            stop, compile -> tokens.last().takeIf(::isPackage)
            else -> null
        }
    }

    private fun isQuery(tokens: List<String>): Boolean = when {
        tokens in queries -> true
        tokens.size == 2 && tokens.first() == "getprop" -> tokens[1] in properties
        tokens.size == 3 && tokens.take(2) in packageQueries -> isPackage(tokens[2])
        tokens.take(3) == listPackages -> when (tokens.size) {
            3 -> true
            4 -> tokens[3] in filters || isPackage(tokens[3])
            5 -> tokens[3] in filters && isPackage(tokens[4])
            else -> false
        }
        else -> false
    }

    fun arguments(tokens: List<String>, elevated: Boolean): List<String> {
        require(tokens.size in 1..12) { "命令需要 1 到 12 个参数（含命令名）" }
        val input = tokens.toList()
        require(input.all(tokenPattern::matches)) { "命令参数含不支持的字符或长度超出 1 到 255" }
        val target = thirdPartyTarget(input)
        if (target != null) {
            require(elevated) { "应用维护需要单独授权 Root" }
            require(target != BuildConfig.APPLICATION_ID) { "不能对 aDrive 自身执行维护操作" }
            // Android's default force-stop can affect other users on the same phone.
            if (input.first() == "am") return listOf("/system/bin/am", "force-stop", "--user", "current", target)
        } else {
            require(isQuery(input)) { "不支持此设备命令或参数组合" }
        }
        return listOf("/system/bin/${input.first()}") + input.drop(1)
    }
}
