package io.github.wlyzqm.adrive.control

import org.json.JSONObject
import java.util.UUID
import kotlin.math.roundToInt

internal fun JSONObject.number(key: String, allowed: IntRange, default: Int? = null): Int {
    val value = if (has(key)) get(key) as? Int else default
    require(value != null && value in allowed) { "参数无效：$key" }
    return value
}

internal data class Screen(val width: Int, val height: Int, val rotation: Int) {
    fun data(): JSONObject = JSONObject().put("screenWidth", width).put("screenHeight", height)

    fun point(x: Int, y: Int): Pair<Int, Int> {
        require(x in 0 until width && y in 0 until height) { "坐标超出屏幕" }
        return x to y
    }
}

internal class Frame(val screen: Screen, args: JSONObject, private val capturedAt: Long) {
    private val crop = if (args.has("crop")) args.getJSONObject("crop") else null
    val left = crop?.number("x", 0 until screen.width) ?: 0
    val top = crop?.number("y", 0 until screen.height) ?: 0
    val sourceWidth = crop?.number("width", 1..screen.width - left) ?: screen.width
    val sourceHeight = crop?.number("height", 1..screen.height - top) ?: screen.height
    val quality = args.number("quality", 35..95, 80)
    private val scale = minOf(1.0, args.number("width", 240..2160, 540).toDouble() / sourceWidth, 4096.0 / sourceHeight)
    val width = (sourceWidth * scale).roundToInt().coerceAtLeast(1)
    val height = (sourceHeight * scale).roundToInt().coerceAtLeast(1)
    val id = UUID.randomUUID().toString()

    fun data(): JSONObject = screen.data().put("width", width).put("height", height)
        .put("originX", left).put("originY", top).put("frame", id)

    fun checkValid(token: String, now: Long, current: Screen) {
        require(token == id && now - capturedAt in 0L..60_000L && current == screen) {
            "截图已过期，请重新截图定位"
        }
    }

    fun point(x: Int, y: Int): Pair<Int, Int> {
        require(x in 0 until width && y in 0 until height) { "坐标超出截图" }
        return (left + x * sourceWidth / width) to (top + y * sourceHeight / height)
    }
}
