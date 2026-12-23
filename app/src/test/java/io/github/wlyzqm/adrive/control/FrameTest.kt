package io.github.wlyzqm.adrive.control

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class FrameTest {
    private val screen = Screen(1260, 2820, 0)
    private val now = 10_000L

    @Test fun mapsScaledScreenshotAndCroppedScreenshot() {
        val overview = Frame(screen, JSONObject().put("width", 420), now)
        assertEquals(420, overview.width)
        assertEquals(940, overview.height)
        assertEquals(600 to 1200, overview.point(200, 400))
        val args = JSONObject("""{"width":300,"crop":{"x":60,"y":500,"width":900,"height":900}}""")
        val cropped = Frame(screen, args, now)
        assertEquals(300, cropped.height)
        assertEquals(60 to 500, cropped.point(0, 0))
        assertEquals(957 to 1397, cropped.point(299, 299))
        assertThrows(IllegalArgumentException::class.java) { cropped.point(300, 25) }
    }

    @Test fun rejectsStaleTokenExpiredFrameOrRotation() {
        val frame = Frame(screen, JSONObject(), now)
        frame.checkValid(frame.id, now + 60_000, screen)
        assertThrows(IllegalArgumentException::class.java) { frame.checkValid("old", now, screen) }
        assertThrows(IllegalArgumentException::class.java) { frame.checkValid(frame.id, now + 60_001, screen) }
        assertThrows(IllegalArgumentException::class.java) { frame.checkValid(frame.id, now, screen.copy(rotation = 2)) }
    }

    @Test fun rejectsInvalidCropAndNumbersWithoutCoercion() {
        listOf(
            """{"width":220}""",
            """{"width":540.5}""",
            """{"quality":"80"}""",
            """{"crop":{"x":1250,"y":0,"width":11,"height":10}}""",
            """{"crop":{"x":0,"y":-1,"width":1,"height":1}}"""
        ).forEach { json ->
            assertThrows(IllegalArgumentException::class.java) { Frame(screen, JSONObject(json), now) }
        }
    }
}
