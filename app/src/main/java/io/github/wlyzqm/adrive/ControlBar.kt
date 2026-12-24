package io.github.wlyzqm.adrive

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.hardware.display.DisplayManager
import android.view.*
import android.widget.ImageView
import android.widget.LinearLayout
import kotlin.math.abs
import kotlin.math.roundToInt

/** Only the visible capsule receives touches. Dragging on either button cancels the click. */
internal class ControlBar(context: Context, toggle: () -> Unit, stop: () -> Unit, review: () -> Unit) {
    private val type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    private val display = checkNotNull(context.getSystemService(DisplayManager::class.java)!!.getDisplay(Display.DEFAULT_DISPLAY))
    private val window = context.createDisplayContext(display).createWindowContext(type, null)
    private val manager = window.getSystemService(WindowManager::class.java)!!
    private val slop = ViewConfiguration.get(window).scaledTouchSlop
    private fun dp(value: Int) = (value * window.resources.displayMetrics.density).roundToInt()
    private val params = WindowManager.LayoutParams(
        dp(90), dp(34), type, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.LEFT
        x = dp(8)
        y = dp(140)
    }
    private val bar = LinearLayout(window).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutDirection = View.LAYOUT_DIRECTION_LTR
        gravity = Gravity.CENTER_VERTICAL
        background = GradientDrawable().apply {
            setColor(Color.argb(238, 32, 34, 40))
            setStroke(dp(1), Color.argb(38, 255, 255, 255))
            cornerRadius = dp(17).toFloat()
        }
        setPadding(0, 0, 0, 0)
        clipToOutline = true
    }
    private val pauseButton: ImageView
    private var reviewing = false

    init {
        icon(R.drawable.ic_grip, 22, "拖动悬浮条")
        pauseButton = icon(R.drawable.ic_pause, 34, "暂停操控") {
            if (reviewing) review() else toggle()
        }
        icon(R.drawable.ic_stop, 34, "停止并断开", stop)
    }

    fun update(paused: Boolean, pending: Boolean) {
        reviewing = pending
        val (image, label) = when {
            pending -> R.drawable.ic_shield to "查看 Root 授权申请"
            paused -> R.drawable.ic_play to "继续操控"
            else -> R.drawable.ic_pause to "暂停操控"
        }
        pauseButton.setImageResource(image)
        pauseButton.contentDescription = label
    }

    private fun icon(image: Int, width: Int, label: String, click: (() -> Unit)? = null): ImageView {
        val button = ImageView(window).apply {
            setImageResource(image)
            contentDescription = label
            scaleType = ImageView.ScaleType.CENTER
            if (click != null) {
                isFocusable = true
                setOnClickListener { click() }
                background = RippleDrawable(ColorStateList.valueOf(0x35FFFFFF), null, null)
            }
            setOnTouchListener(Drag())
        }
        bar.addView(button, LinearLayout.LayoutParams(dp(width), dp(34)))
        return button
    }

    private inner class Drag : View.OnTouchListener {
        private var startX = 0f
        private var startY = 0f
        private var originX = 0
        private var originY = 0
        private var dragging = false

        override fun onTouch(view: View, event: MotionEvent): Boolean {
            val dx = event.rawX - startX
            val dy = event.rawY - startY
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX
                    startY = event.rawY
                    originX = params.x
                    originY = params.y
                    dragging = false
                    view.isPressed = view.isClickable
                }
                MotionEvent.ACTION_MOVE -> {
                    if (abs(dx) + abs(dy) > slop) dragging = true
                    if (dragging) {
                        view.isPressed = false
                        val bounds = manager.currentWindowMetrics.bounds
                        params.x = (originX + dx.roundToInt()).coerceIn(0, (bounds.width() - bar.width).coerceAtLeast(0))
                        params.y = (originY + dy.roundToInt()).coerceIn(0, (bounds.height() - bar.height).coerceAtLeast(0))
                        manager.updateViewLayout(bar, params)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragging && view.isPressed) view.performClick()
                    view.isPressed = false
                }
                MotionEvent.ACTION_CANCEL -> view.isPressed = false
            }
            return true
        }
    }

    fun show() = manager.addView(bar, params)
    fun hide() {
        if (bar.isAttachedToWindow) manager.removeView(bar)
    }
}
