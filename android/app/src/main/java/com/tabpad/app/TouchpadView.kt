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
    private val onFrame: (ByteArray) -> Unit
) : View(context) {

    companion object {
        private const val MAX_X = 4095
        private const val MAX_Y = 2559
        private const val MAX_POINTERS = 10
        private const val MAGIC: Byte = 0x54
        private const val VERSION: Byte = 1
    }

    private data class TouchPoint(val x: Float, val y: Float)

    private val activePoints = mutableListOf<TouchPoint>()

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1E2430")
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }

    private val fingerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#3360A5FA")
        style = Paint.Style.FILL
    }

    private val fingerStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#8860A5FA")
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }

    private val statusBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CC161A23")
        style = Paint.Style.FILL
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CBD5E1")
        textSize = 30f
        textAlign = Paint.Align.LEFT
    }

    private val borderRect = RectF()
    private val pillRect = RectF()

    @Volatile
    var isConnected: Boolean = false
        set(value) {
            field = value
            postInvalidate()
        }

    init {
        setBackgroundColor(Color.parseColor("#0D0F14"))
        isFocusable = true
        isFocusableInTouchMode = true
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            systemGestureExclusionRects = listOf(Rect(0, 0, width, height))
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val pad = 18f
        borderRect.set(pad, pad, width - pad, height - pad)
        canvas.drawRoundRect(borderRect, 36f, 36f, borderPaint)

        for (pt in activePoints) {
            canvas.drawCircle(pt.x, pt.y, 46f, fingerPaint)
            canvas.drawCircle(pt.x, pt.y, 46f, fingerStrokePaint)
        }

        // Minimalist status pill at top center
        val label = if (isConnected) "USB · Conectado" else "Esperando PC..."
        val textW = textPaint.measureText(label)
        val pillW = textW + 76f
        val pillH = 56f
        val pillLeft = (width - pillW) / 2f
        val pillTop = 34f
        pillRect.set(pillLeft, pillTop, pillLeft + pillW, pillTop + pillH)
        canvas.drawRoundRect(pillRect, 28f, 28f, statusBgPaint)

        dotPaint.color = if (isConnected) Color.parseColor("#22C55E") else Color.parseColor("#F59E0B")
        canvas.drawCircle(pillLeft + 28f, pillTop + pillH / 2f, 8f, dotPaint)

        val fm = textPaint.fontMetrics
        val textY = pillTop + pillH / 2f - (fm.ascent + fm.descent) / 2f
        canvas.drawText(label, pillLeft + 48f, textY, textPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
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
        invalidate()
        return true
    }
}
