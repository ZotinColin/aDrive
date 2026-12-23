package io.github.wlyzqm.adrive

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.view.*
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.roundToInt

internal class StopBubble(context: Context, stop: () -> Unit) {
    private val manager = context.getSystemService(WindowManager::class.java)!!
    private val density = context.resources.displayMetrics.density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val params = WindowManager.LayoutParams(
        (72 * density).toInt(), (48 * density).toInt(),
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        x = (12 * density).toInt()
        y = (144 * density).toInt()
    }
    private val view = TextView(context).apply {
        text = "停止"
        contentDescription = "停止受控模式"
        gravity = Gravity.CENTER
        textSize = 15f
        setTextColor(Color.WHITE)
        background = GradientDrawable().apply {
            setColor(Color.rgb(201, 51, 54))
            cornerRadius = density * 24
        }
        setOnClickListener { stop() }
        var startX = 0f
        var startY = 0f
        var originX = 0
        var originY = 0
        var dragged = false
        setOnTouchListener { _, e ->
            val dx = e.rawX - startX
            val dy = e.rawY - startY
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = e.rawX
                    startY = e.rawY
                    originX = params.x
                    originY = params.y
                    dragged = false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (abs(dx) + abs(dy) > slop) dragged = true
                    if (dragged) {
                        val bounds = manager.currentWindowMetrics.bounds
                        params.x = (originX + dx.roundToInt()).coerceIn(0, (bounds.width() - width).coerceAtLeast(0))
                        params.y = (originY + dy.roundToInt()).coerceIn(0, (bounds.height() - height).coerceAtLeast(0))
                        manager.updateViewLayout(this, params)
                    }
                }
                MotionEvent.ACTION_UP -> if (!dragged) performClick()
            }
            true
        }
    }

    fun show() = manager.addView(view, params)
    fun hide() {
        if (view.isAttachedToWindow) manager.removeView(view)
    }
}
