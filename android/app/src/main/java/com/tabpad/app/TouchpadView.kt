package com.tabpad.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.view.MotionEvent
import android.view.View
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

class TouchpadView(
    context: Context,
    private val onFrame: (ByteArray) -> Unit,
    private val onMenuClick: () -> Unit
) : View(context) {

    companion object {
        private const val MAX_X = 4095
        private const val MAX_Y = 2559
        private const val MAX_POINTERS = 10
        private const val MAGIC: Byte = 0x54
        private const val VERSION: Byte = 1
        private const val HUD_TIMEOUT_MS = 2500L
    }

    private data class TouchPoint(val x: Float, val y: Float)

    private val activePoints = mutableListOf<TouchPoint>()

    private val fingerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2260A5FA")
        style = Paint.Style.FILL
    }

    private val statusBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CC111111")
        style = Paint.Style.FILL
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#94A3B8")
        textSize = 28f
        textAlign = Paint.Align.LEFT
    }

    private val menuIconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#33FFFFFF")
        style = Paint.Style.FILL
    }

    private val pillRect = RectF()
    private val menuHitRect = RectF()
    private var menuTouchDown = false
    private var hudVisibleUntil = 0L

    private val hideHudRunnable = Runnable { invalidate() }

    @Volatile
    var isConnected: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                flashHud()
            } else {
                field = value
            }
        }

    var showTouchFeedback: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    var strictOledMode: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    init {
        setBackgroundColor(Color.BLACK)
        isFocusable = true
        isFocusableInTouchMode = true
        flashHud()
    }

    fun flashHud() {
        hudVisibleUntil = System.currentTimeMillis() + HUD_TIMEOUT_MS
        removeCallbacks(hideHudRunnable)
        postDelayed(hideHudRunnable, HUD_TIMEOUT_MS + 50)
        postInvalidate()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val btnSize = 110f
        menuHitRect.set(width - btnSize - 16f, 16f, width - 16f, btnSize + 16f)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            systemGestureExclusionRects = listOf(Rect(0, 0, width, height))
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        if (showTouchFeedback) {
            for (pt in activePoints) {
                canvas.drawCircle(pt.x, pt.y, 40f, fingerPaint)
            }
        }

        // Transient status pill (fades away completely to avoid OLED burn-in)
        if (System.currentTimeMillis() < hudVisibleUntil) {
            val label = if (isConnected) "USB · Conectado" else "Esperando PC..."
            val textW = textPaint.measureText(label)
            val pillW = textW + 72f
            val pillH = 52f
            val pillLeft = (width - pillW) / 2f
            val pillTop = 28f
            pillRect.set(pillLeft, pillTop, pillLeft + pillW, pillTop + pillH)
            canvas.drawRoundRect(pillRect, 26f, 26f, statusBgPaint)

            dotPaint.color = if (isConnected) Color.parseColor("#22C55E") else Color.parseColor("#F59E0B")
            canvas.drawCircle(pillLeft + 26f, pillTop + pillH / 2f, 7f, dotPaint)

            val fm = textPaint.fontMetrics
            val textY = pillTop + pillH / 2f - (fm.ascent + fm.descent) / 2f
            canvas.drawText(label, pillLeft + 44f, textY, textPaint)
        }

        // Subtle menu dots in top-right corner (hidden in strict OLED mode)
        if (!strictOledMode) {
            val cx = menuHitRect.centerX()
            val cy = menuHitRect.centerY()
            canvas.drawCircle(cx - 14f, cy, 4.5f, menuIconPaint)
            canvas.drawCircle(cx, cy, 4.5f, menuIconPaint)
            canvas.drawCircle(cx + 14f, cy, 4.5f, menuIconPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked

        // Single-finger tap inside top-right menu zone opens menu
        if (action == MotionEvent.ACTION_DOWN && event.pointerCount == 1 &&
            menuHitRect.contains(event.x, event.y)
        ) {
            menuTouchDown = true
            return true
        }
        if (menuTouchDown) {
            if (action == MotionEvent.ACTION_MOVE && event.pointerCount == 1 &&
                menuHitRect.contains(event.x, event.y)
            ) {
                return true
            }
            if (action == MotionEvent.ACTION_UP && menuHitRect.contains(event.x, event.y)) {
                menuTouchDown = false
                onMenuClick()
                return true
            }
            menuTouchDown = false
        }

        val upIndex = if (action == MotionEvent.ACTION_POINTER_UP) event.actionIndex else -1
        val isAllUp = (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL)

        activePoints.clear()
        val w = width.coerceAtLeast(1).toFloat()
        val h = height.coerceAtLeast(1).toFloat()

        val count = if (isAllUp) 0 else event.pointerCount.coerceAtMost(MAX_POINTERS)
        val ids = IntArray(count)
        val xs = IntArray(count)
        val ys = IntArray(count)
        var outCount = 0

        for (i in 0 until count) {
            if (i == upIndex) continue
            val px = event.getX(i).coerceIn(0f, w)
            val py = event.getY(i).coerceIn(0f, h)
            activePoints.add(TouchPoint(px, py))

            ids[outCount] = event.getPointerId(i)
            xs[outCount] = ((px / w) * MAX_X).roundToInt().coerceIn(0, MAX_X)
            ys[outCount] = ((py / h) * MAX_Y).roundToInt().coerceIn(0, MAX_Y)
            outCount++
        }

        val buf = ByteBuffer.allocate(4 + outCount * 8).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(MAGIC)
        buf.put(VERSION)
        buf.put(outCount.toByte())
        buf.put(0)
        for (i in 0 until outCount) {
            buf.putInt(ids[i])
            buf.putShort(xs[i].toShort())
            buf.putShort(ys[i].toShort())
        }
        onFrame(buf.array())
        if (showTouchFeedback) invalidate()
        return true
    }
}
