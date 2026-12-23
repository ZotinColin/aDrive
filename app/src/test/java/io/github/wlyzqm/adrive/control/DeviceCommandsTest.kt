package io.github.wlyzqm.adrive.control

import io.github.wlyzqm.adrive.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class DeviceCommandsTest {
    private val app = "org.example.App_2"

    private fun reject(tokens: List<String>, elevated: Boolean) {
        assertThrows(tokens.toString(), IllegalArgumentException::class.java) {
            DeviceCommands.arguments(tokens, elevated)
        }
    }

    @Test fun diagnosticCommandsHaveFixedPathsAndExactArguments() {
        val commands = mutableListOf(
            "id", "id -u", "uptime", "df -h /data", "df -h /system", "wm size", "wm density",
            "dumpsys battery", "dumpsys cpuinfo", "dumpsys meminfo", "dumpsys meminfo $app",
            "dumpsys package $app", "pm path $app", "pm list packages", "pm list packages $app"
        )
        for (flag in listOf("-3", "-s", "-e", "-d")) {
            commands += "pm list packages $flag"
            commands += "pm list packages $flag $app"
        }
        for (property in listOf(
            "ro.product.brand", "ro.product.manufacturer", "ro.product.model", "ro.product.device",
            "ro.product.cpu.abi", "ro.product.cpu.abilist", "ro.build.version.release",
            "ro.build.version.sdk", "ro.build.version.security_patch"
        )) commands += "getprop $property"
        for (command in commands) {
            val tokens = command.split(' ')
            assertNull(DeviceCommands.thirdPartyTarget(tokens))
            for (elevated in listOf(false, true)) {
                assertEquals("/system/bin/$command".split(' '), DeviceCommands.arguments(tokens, elevated))
                reject(tokens + "--help", elevated)
            }
        }
    }

    @Test fun maintenanceRequiresRootAndExcludesSelf() {
        val stop = listOf("am", "force-stop")
        val compile = listOf("cmd", "package", "compile", "-m", "speed-profile", "-f")
        for (prefix in listOf(stop, compile)) {
            assertEquals(app, DeviceCommands.thirdPartyTarget(prefix + app))
            reject(prefix + app, false)
            reject(prefix + BuildConfig.APPLICATION_ID, true)
            reject(prefix, true)
            reject(prefix + app + "--user", true)
            assertNull(DeviceCommands.thirdPartyTarget(prefix + app + "--user"))
        }
        assertEquals(listOf("/system/bin/am", "force-stop", "--user", "current", app),
            DeviceCommands.arguments(stop + app, true))
        assertEquals(listOf("/system/bin/cmd", "package", "compile", "-m", "speed-profile", "-f", app),
            DeviceCommands.arguments(compile + app, true))
    }

    @Test fun refusesCommandsOutsideTheAllowedFormsEvenWithRoot() {
        for (command in listOf(
            "/system/bin/id", "./id", "bin/../id", "sh -c id", "su -c id", "ip addr", "ping localhost",
            "id -g", "uptime -p", "df -h /", "df -h /data/..", "wm size reset", "wm density 320",
            "getprop", "getprop ro.serialno", "getprop ro.boot.serialno", "getprop ro.product.model default",
            "dumpsys", "dumpsys battery reset", "dumpsys meminfo -a", "dumpsys meminfo 123",
            "dumpsys package", "dumpsys account", "dumpsys wifi", "pm list packages -3 -s",
            "pm list packages $app -3", "pm list packages -U", "pm list packages --user 0",
            "pm path", "pm clear $app", "pm uninstall $app", "am start $app",
            "am force-stop --user all $app", "cmd package compile -m speed -f $app",
            "cmd package compile -m speed-profile -f -a", "cmd package compile -m speed-profile $app"
        )) {
            val tokens = command.split(' ')
            assertNull(DeviceCommands.thirdPartyTarget(tokens))
            reject(tokens, true)
        }
    }

    @Test fun rejectsMalformedTokensAndNonPackageFilters() {
        reject(emptyList(), true)
        reject(List(13) { "id" }, true)
        val max = "a." + "b".repeat(253)
        assertEquals(max, DeviceCommands.arguments(listOf("pm", "path", max), false).last())
        for (invalid in listOf(
            "", "android", ".abc", "org..app", "com.2", "org.中文", "org/app", "$app:remote",
            "$app\n", "$app id", "$app;id", "$app|id", "$app&&id", "$app\$(id)", max + "b"
        )) {
            val stop = listOf("am", "force-stop", invalid)
            assertNull(DeviceCommands.thirdPartyTarget(stop))
            reject(stop, true)
            reject(listOf("pm", "path", invalid), true)
            reject(listOf("pm", "list", "packages", "-3", invalid), true)
            reject(listOf("dumpsys", "package", invalid), true)
        }
    }
}
