package io.github.wlyzqm.adrive.control

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Point
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.PowerManager
import android.os.SystemClock
import android.util.Base64
import android.view.Display
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/** One engine per locally approved session. Calls are serialized by PhoneLink. */
internal class ControlEngine(
    context: Context,
    private val backend: String,
    private val permissions: CommandAccess,
    private val requestRoot: (String) -> Unit
) : Closeable {
    private val app = context.applicationContext
    private val closed = AtomicBoolean()
    private val privileged = when (backend) {
        "accessibility" -> null
        "root", "shizuku" -> PrivilegedControl(app, backend == "root")
        else -> error("未知操控方式")
    }
    private var latest: Frame? = null
    private var lastScreenshot = 0L
    val capabilities = listOf("screenshot", "inspect", "tap", "swipe", "key", "text", "launch") +
        permissions.capabilities

    fun revokeRoot() { privileged?.revokeRoot() }

    @Suppress("DEPRECATION")
    private fun command(args: JSONObject): JSONObject {
        val runner = checkNotNull(privileged) { "无障碍模式不支持设备命令" }
        val item = DeviceInvocation(args)
        DeviceCommands.thirdPartyTarget(item.tokens)?.let { name ->
            val info = try {
                app.packageManager.getApplicationInfo(name, 0)
            } catch (_: PackageManager.NameNotFoundException) {
                error("应用未安装或 aDrive 无法核实应用身份")
            }
            val system = ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
            check(info.packageName == name && info.flags and system == 0 && info.uid != app.applicationInfo.uid &&
                info.uid % 100000 >= android.os.Process.FIRST_APPLICATION_UID) { "仅允许维护已安装的第三方应用" }
        }
        latest = null
        val data = if (!permissions.authorize(item.elevated)) {
            requestRoot(item.tokens.joinToString(" "))
            JSONObject().put("state", "awaiting_root").put("executed", false)
        } else {
            runner.command(item, permissions)
        }
        return JSONObject().put("data", data)
    }

    private fun access(): DriveAccessibilityService {
        check(!closed.get() && backend == "accessibility") { "会话已停止" }
        return checkNotNull(DriveAccessibilityService.active) { "无障碍服务已关闭" }
    }

    // Resolve the actual launcher (including activity-alias) on the phone. Never
    // accept a component from the peer. Package visibility varies by ROM, so
    // retain package-scoped resolution when there is no unambiguous result.
    companion object {
        @Suppress("DEPRECATION")
        internal fun launcher(manager: PackageManager, pkg: String): Array<String> {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg)
            // A launcher need not declare CATEGORY_DEFAULT. Do not use MATCH_DEFAULT_ONLY.
            val info = try {
                manager.resolveActivity(intent, 0)?.activityInfo
            } catch (_: SecurityException) {
                null
            }
            return if (info != null && info.packageName == pkg && info.enabled && info.exported &&
                Commands.validActivity(info.name)) arrayOf(pkg, info.name) else arrayOf(pkg)
        }
    }

    @Suppress("DEPRECATION")
    private fun readScreen(): Screen {
        check(!closed.get()) { "会话已停止" }
        check(app.getSystemService(PowerManager::class.java)!!.isInteractive &&
            !app.getSystemService(KeyguardManager::class.java)!!.isKeyguardLocked) { "手机已锁定或息屏" }
        val display = checkNotNull(app.getSystemService(DisplayManager::class.java)!!.getDisplay(Display.DEFAULT_DISPLAY))
        // Gestures include the navigation and status bars, unlike app window metrics.
        val size = Point().also(display::getRealSize)
        return Screen(size.x, size.y, display.rotation)
    }

    fun execute(op: String, args: JSONObject): JSONObject {
        permissions.checkInteractive()
        require(op in capabilities && op != "root_command") { "不支持的操作" }
        if (op == "screenshot") return screenshot(args)
        val screen = readScreen()
        if (op == "command") return command(args)
        if (op == "inspect") {
            val data = if (privileged == null) access().inspect() else {
                val focus = privileged.run("inspect").lineSequence().map { it.trim() }
                    .firstOrNull { it.startsWith("mCurrentFocus=") || it.startsWith("mFocusedApp=") }
                JSONObject().put("focus", focus?.take(300) ?: "unknown")
            }
            return JSONObject().put("data", data.put("screenWidth", screen.width).put("screenHeight", screen.height))
        }
        val delay = if (args.has("captureAfterMs")) args.number("captureAfterMs", 0..5000) else null
        val previous = latest
        latest = null
        when (op) {
            "tap", "swipe" -> gesture(op, args, screen, previous)
            "key" -> {
                val value = args.getString("key")
                if (privileged == null) access().key(value) else privileged.run(op, value)
            }
            "text" -> {
                val value = args.getString("text")
                require(value.length in 1..1024) { "文本长度必须为 1 到 1024" }
                if (privileged == null) access().replaceText(value) else privileged.run(op, value)
            }
            "launch" -> {
                val value = args.getString("packageName")
                require(value.length <= 255 && packagePattern.matches(value)) { "包名无效" }
                if (privileged == null) access().launch(value)
                else privileged.run(op, *launcher(app.packageManager, value))
            }
        }
        val result = JSONObject().put("actionExecuted", true)
        if (delay != null) {
            try {
                Thread.sleep(delay.toLong())
                val captured = screenshot(JSONObject())
                captured.getJSONObject("data").put("actionExecuted", true)
                return captured
            } catch (e: Exception) {
                // Retrying an already submitted action could, for example, order twice.
                result.put("captureError", e.message ?: "回看失败")
            }
        }
        return JSONObject().put("data", result)
    }

    private fun gesture(op: String, args: JSONObject, screen: Screen, previous: Frame?) {
        val frame = if (args.has("frame")) {
            checkNotNull(previous) { "请先重新截图" }.also {
                it.checkValid(args.getString("frame"), SystemClock.elapsedRealtime(), screen)
            }
        } else null
        fun point(xKey: String, yKey: String): Pair<Int, Int> {
            val x = args.number(xKey, 0..65535)
            val y = args.number(yKey, 0..65535)
            return frame?.point(x, y) ?: screen.point(x, y)
        }
        val start = point("x", "y")
        val end = if (op == "tap") start else point("toX", "toY")
        val duration = if (op == "tap") args.number("durationMs", 1..5000, 60)
            else args.number("durationMs", 50..5000, 350)
        if (privileged == null) access().gesture(start.first, start.second, end.first, end.second, duration)
        else privileged.run("swipe", start.first.toString(), start.second.toString(),
            end.first.toString(), end.second.toString(), duration.toString())
    }

    private fun screenshot(args: JSONObject): JSONObject {
        latest = null
        if (privileged == null) {
            // Android rate-limits AccessibilityService.takeScreenshot.
            val wait = 550L - (SystemClock.elapsedRealtime() - lastScreenshot)
            if (wait > 0) Thread.sleep(wait)
        }
        val screen = readScreen()
        val frame = Frame(screen, args, SystemClock.elapsedRealtime())
        lastScreenshot = SystemClock.elapsedRealtime()
        val raw = privileged?.screenshot() ?: access().screenshot()
        try {
            check(raw.width == screen.width && raw.height == screen.height && readScreen() == screen) {
                "显示尺寸已变化，请重新截图"
            }
            val source = Rect(frame.left, frame.top, frame.left + frame.sourceWidth, frame.top + frame.sourceHeight)
            val scaled = Bitmap.createBitmap(frame.width, frame.height, Bitmap.Config.ARGB_8888)
            val bytes = ByteArrayOutputStream()
            try {
                Canvas(scaled).drawBitmap(raw, source, Rect(0, 0, frame.width, frame.height), Paint(Paint.FILTER_BITMAP_FLAG))
                check(scaled.compress(Bitmap.CompressFormat.JPEG, frame.quality, bytes)) { "截图编码失败" }
            } finally {
                scaled.recycle()
            }
            check(bytes.size() <= 6 * 1024 * 1024) { "截图过大，请调小宽度或质量" }
            latest = frame
            return JSONObject().put("data", frame.data())
                .put("image", Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP))
        } finally {
            raw.recycle()
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) privileged?.close()
    }
}
