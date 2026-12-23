package io.github.wlyzqm.adrive.control

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CommandsTest {
    @Test fun convertsKnownOperationsToSystemArguments() {
        assertEquals(listOf("/system/bin/input", "text", "SER8%s8745HS"),
            Commands.arguments("text", arrayOf("SER8 8745HS")))
        assertEquals(listOf("/system/bin/input", "keyevent", "66"),
            Commands.arguments("key", arrayOf("enter")))
        assertEquals("com.jingdong.app.mall", Commands.arguments("launch", arrayOf("com.jingdong.app.mall")).last())
        assertEquals(listOf("/system/bin/screencap", "-p"), Commands.arguments("screenshot", emptyArray()))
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
