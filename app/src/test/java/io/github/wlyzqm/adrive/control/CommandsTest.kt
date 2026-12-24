package io.github.wlyzqm.adrive.control

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandsTest {
    @Test fun convertsKnownOperationsToSystemArguments() {
        assertEquals(listOf("/system/bin/input", "text", "SER8%s8745HS"),
            Commands.arguments("text", arrayOf("SER8 8745HS")))
        assertEquals(listOf("/system/bin/input", "keyevent", "66"),
            Commands.arguments("key", arrayOf("enter")))
        assertEquals(listOf("/system/bin/am", "start", "--user", "current",
            "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER",
            "-p", "com.jingdong.app.mall"), Commands.arguments("launch", arrayOf("com.jingdong.app.mall")))
        assertEquals(listOf("/system/bin/screencap", "-p"), Commands.arguments("screenshot", emptyArray()))
    }

    @Test fun launchDoesNotRetryAnExistingTaskOrMistakeItForAnError() {
        assertNull(Commands.launchFailure(0, "Starting: Intent { act=android.intent.action.MAIN }"))
        assertNull(Commands.launchFailure(0,
            "Warning: Activity not started, its current task has been brought to the front"))
        assertNull(Commands.launchFailure(0,
            "Warning: Activity not started, intent has been delivered to currently running top-most instance."))
        assertTrue(Commands.launchFailure(0,
            "Warning: Activity not started because the current activity is being kept for the user.")!!
            .contains("核对前台应用"))
    }

    @Test fun explicitLauncherUsesOnlyOneComponentInTheRequestedPackage() {
        val target = Commands.arguments("launch", arrayOf("com.example.app", "org.vendor.LauncherAlias"))
        assertEquals(listOf("-n", "com.example.app/org.vendor.LauncherAlias"), target.takeLast(2))
        assertTrue("-p" !in target)
        for (entry in listOf("other.app/Main", "a.b.C --user 0", "a.b\$x", "com.test;id", "")) {
            assertThrows(IllegalArgumentException::class.java) {
                Commands.arguments("launch", arrayOf("com.example.app", entry))
            }
        }
    }

    @Test fun launchFailuresUseKnownCausesWithoutForwardingSystemOutput() {
        val missing = "Error: Activity not started, unable to resolve Intent { pkg=org.private.app }"
        val message = Commands.launchFailure(1, missing)!!
        assertTrue(message.contains("未找到桌面入口"))
        assertTrue(!message.contains("org.private.app"))
        assertTrue(Commands.launchFailure(0, "Error type 3")!!.contains("桌面入口"))
        assertTrue(Commands.launchFailure(1,
            "Error: Activity not started, you do not have permission to access it.")!!.contains("系统拒绝"))
        assertTrue(Commands.launchFailure(255,
            "Exception occurred while executing 'start':\njava.lang.SecurityException: Permission Denial")!!
            .contains("系统拒绝"))
        assertTrue(Commands.launchFailure(0, "Error: unknown error code -1")!!.contains("核对前台应用"))
        assertEquals("无法确认应用已启动，请用 adrive_inspect 或截图核对前台应用（退出码 17）",
            Commands.launchFailure(17, "unclassified system output"))
    }

    @Test fun rejectsUnrecognizedOperationsAndUnsafeArguments() {
        assertThrows(IllegalStateException::class.java) { Commands.arguments("shell", arrayOf("id")) }
        assertThrows(IllegalStateException::class.java) { Commands.arguments("key", arrayOf("power")) }
        listOf("a;b", "a\nb", "a|b", "a'b", "a%b", "a&b", "a\$b", "安卓", "a".repeat(1025)).forEach { token ->
            assertThrows(IllegalArgumentException::class.java) { Commands.arguments("text", arrayOf(token)) }
            assertThrows(IllegalArgumentException::class.java) { Commands.arguments("launch", arrayOf("org.$token")) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            Commands.arguments("swipe", arrayOf("1", "2", "3", "4", "5001"))
        }
    }
}
