package io.github.wlyzqm.adrive.control

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class DriveAccessibilityService : AccessibilityService() {
    companion object {
        private val connection = MutableStateFlow(false)
        val connected: StateFlow<Boolean> = connection.asStateFlow()
        @Volatile internal var active: DriveAccessibilityService? = null
            private set(value) {
                field = value
                connection.value = value != null
            }
    }

    override fun onServiceConnected() { active = this }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        if (active === this) active = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (active === this) active = null
        super.onDestroy()
    }

    internal fun screenshot(): Bitmap {
        val pending = CompletableFuture<Bitmap>()
        takeScreenshot(Display.DEFAULT_DISPLAY, Dispatchers.Default.asExecutor(), object : TakeScreenshotCallback {
            override fun onSuccess(screenshot: ScreenshotResult) {
                try {
                    screenshot.hardwareBuffer.use { buffer ->
                        if (pending.isDone) return
                        val hardware = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                            ?: error("无法读取截图")
                        try {
                            val pixels = hardware.copy(Bitmap.Config.ARGB_8888, false) ?: error("无法转换截图")
                            if (!pending.complete(pixels)) pixels.recycle()
                        } finally {
                            hardware.recycle()
                        }
                    }
                } catch (e: Exception) {
                    pending.completeExceptionally(e)
                }
            }

            override fun onFailure(errorCode: Int) {
                val message = if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                    "截图间隔过短，请稍后重试"
                } else "系统拒绝截图（$errorCode）"
                pending.completeExceptionally(IllegalStateException(message))
            }
        })
        try {
            return pending.get(6, TimeUnit.SECONDS)
        } finally {
            pending.cancel(false)
        }
    }

    internal fun gesture(x: Int, y: Int, endX: Int, endY: Int, durationMs: Int) {
        val path = Path().apply {
            moveTo(x.toFloat(), y.toFloat())
            if (x != endX || y != endY) lineTo(endX.toFloat(), endY.toFloat())
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs.toLong()))
            .build()
        val finished = CompletableFuture<Boolean>()
        val accepted = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription) { finished.complete(true) }
            override fun onCancelled(gestureDescription: GestureDescription) { finished.complete(false) }
        }, null)
        check(accepted && finished.get(durationMs + 3000L, TimeUnit.MILLISECONDS)) { "手势被系统取消" }
    }

    private fun editor(): AccessibilityNodeInfo {
        val node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        check(node != null && node.isEditable && !node.isPassword) { "请先聚焦非密码输入框" }
        return node
    }

    internal fun replaceText(value: String, node: AccessibilityNodeInfo = editor()) {
        val arguments = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }
        check(node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)) { "输入框不支持替换文字" }
    }

    private fun delete() {
        val node = editor()
        val text = node.text?.toString().orEmpty()
        val start = minOf(node.textSelectionStart, node.textSelectionEnd)
        val end = maxOf(node.textSelectionStart, node.textSelectionEnd)
        check(start >= 0 && end <= text.length) { "无法确定光标位置" }
        if (end == 0) return
        val cursor = if (start == end) text.offsetByCodePoints(start, -1) else start
        replaceText(text.removeRange(cursor, end), node)
        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, cursor)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cursor)
        })
    }

    internal fun key(key: String) {
        val success = when (key) {
            "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            "enter" -> editor().performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            "delete" -> return delete()
            else -> error("不支持的按键")
        }
        check(success) { "当前页面不支持此按键" }
    }

    internal fun launch(pkg: String) {
        val intent = packageManager.getLaunchIntentForPackage(pkg) ?: error("未找到可启动的应用")
        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    internal fun inspect(): JSONObject {
        val root = rootInActiveWindow ?: error("当前窗口未提供无障碍节点")
        check(root.packageName?.toString() != packageName) { "不读取 aDrive 配对页面" }
        val nodes = JSONArray()
        val pending = ArrayDeque<AccessibilityNodeInfo>()
        pending.add(root)
        var remaining = 320
        var truncated = false
        while (pending.isNotEmpty()) {
            val node = pending.removeFirst()
            remaining--
            if (node.isPassword) continue
            if (node.isVisibleToUser && (node.isClickable || node.isEditable || node.isScrollable ||
                    !node.text.isNullOrEmpty() || !node.contentDescription.isNullOrEmpty())) {
                val bounds = Rect().also(node::getBoundsInScreen)
                nodes.put(JSONObject().apply {
                    put("class", node.className?.take(160)?.toString())
                    put("id", node.viewIdResourceName?.take(160))
                    put("text", node.text?.take(160)?.toString())
                    put("description", node.contentDescription?.take(160)?.toString())
                    put("clickable", node.isClickable)
                    put("editable", node.isEditable)
                    put("scrollable", node.isScrollable)
                    put("focused", node.isFocused)
                    put("bounds", JSONArray().put(bounds.left).put(bounds.top).put(bounds.right).put(bounds.bottom))
                })
            }
            val limit = minOf(node.childCount, remaining - pending.size)
            if (limit < node.childCount) truncated = true
            for (i in 0 until limit) node.getChild(i)?.let(pending::addLast)
        }
        return JSONObject().put("packageName", root.packageName?.toString())
            .put("nodes", nodes).put("truncated", truncated)
    }
}
