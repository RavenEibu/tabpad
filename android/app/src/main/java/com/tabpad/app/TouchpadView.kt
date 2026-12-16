package com.tabpad.app

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.view.MotionEvent
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

class TouchpadView(
    context: Context,
    private val prefs: TabPadPrefs,
    private val haptics: HapticEngine,
    private val onFrame: (ByteArray) -> Unit,
    private val onMenuClick: () -> Unit
) : View(context) {

    companion object {
        private const val MAX_X = 4095
        private const val MAX_Y = 2559
        private const val MAX_POINTERS = 10
        private const val MAGIC: Byte = 0x54
        private const val VERSION: Byte = 1
        private const val HUD_HOLD_MS = 2600L
        private const val HUD_FADE_MS = 450L
    }

    private data class TouchPoint(val x: Float, val y: Float)

    private val activePoints = mutableListOf<TouchPoint>()
    private val density = resources.displayMetrics.density

    private val fingerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#2460A5FA")
        style = Paint.Style.FILL
    }

    private val statusBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#181A20")
        style = Paint.Style.FILL
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CBD5E1")
        textSize = 13f * density
        textAlign = Paint.Align.LEFT
    }

    private val menuIconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    private val pillRect = RectF()
    private val menuHitRect = RectF()
    private var menuTouchDown = false
    private var safeInsetTop = 0f
    private var safeInsetRight = 0f
    private var hudAlpha = 1f
    private var fadeAnimator: ValueAnimator? = null

    private val startFadeRunnable = Runnable {
        fadeAnimator?.cancel()
        fadeAnimator = ValueAnimator.ofFloat(hudAlpha, 0f).apply {
            duration = HUD_FADE_MS
            addUpdateListener {
                hudAlpha = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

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

    init {
        setBackgroundColor(Color.BLACK)
        isFocusable = true
        isFocusableInTouchMode = true

        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            val cut = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            safeInsetTop = cut.top.toFloat()
            safeInsetRight = cut.right.toFloat()
            updateMenuHitRect()
            insets
        }
        flashHud()
    }

    fun flashHud() {
        post {
            fadeAnimator?.cancel()
            removeCallbacks(startFadeRunnable)
            hudAlpha = 1f
            invalidate()
            postDelayed(startFadeRunnable, HUD_HOLD_MS)
        }
    }

    fun refreshAppearance() {
        invalidate()
    }

    private fun updateMenuHitRect() {
        val targetPx = 56f * density
        val marginPx = 10f * density
        val right = width - safeInsetRight - marginPx
        val top = safeInsetTop + marginPx
        menuHitRect.set(right - targetPx, top, right, top + targetPx)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        updateMenuHitRect()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            systemGestureExclusionRects = listOf(Rect(0, 0, width, height))
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        if (prefs.showTouchFeedback) {
            val r = 24f * density
            for (pt in activePoints) {
                canvas.drawCircle(pt.x, pt.y, r, fingerPaint)
            }
        }

        // Transient status pill (fades to 0% alpha so OLED pixels turn fully off)
        if (hudAlpha > 0.01f) {
            val label = if (isConnected) "USB · Conectado" else "Esperando PC..."
            val textW = textPaint.measureText(label)
            val pillH = 34f * density
            val pillW = textW + 44f * density
            val pillLeft = (width - pillW) / 2f
            val pillTop = safeInsetTop + 16f * density
            pillRect.set(pillLeft, pillTop, pillLeft + pillW, pillTop + pillH)

            statusBgPaint.alpha = (hudAlpha * 215).roundToInt()
            canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, statusBgPaint)

            dotPaint.color = if (isConnected) Color.parseColor("#22C55E") else Color.parseColor("#F59E0B")
            dotPaint.alpha = (hudAlpha * 255).roundToInt()
            canvas.drawCircle(pillLeft + 16f * density, pillTop + pillH / 2f, 4f * density, dotPaint)

            textPaint.alpha = (hudAlpha * 240).roundToInt()
            val fm = textPaint.fontMetrics
            val textY = pillTop + pillH / 2f - (fm.ascent + fm.descent) / 2f
            canvas.drawText(label, pillLeft + 28f * density, textY, textPaint)
        }

        // Menu icon (···) at top-right: completely hidden after fade in strict OLED mode,
        // or ultra-dim (15% alpha) when strict OLED is off
        val iconAlpha = if (prefs.strictOledMode) hudAlpha * 0.45f else maxOf(hudAlpha * 0.55f, 0.16f)
        if (iconAlpha > 0.01f) {
            menuIconPaint.alpha = (iconAlpha * 255).roundToInt()
            val cx = menuHitRect.centerX()
            val cy = menuHitRect.centerY()
            val dotR = 2.6f * density
            val gap = 8.5f * density
            canvas.drawCircle(cx - gap, cy, dotR, menuIconPaint)
            canvas.drawCircle(cx, cy, dotR, menuIconPaint)
            canvas.drawCircle(cx + gap, cy, dotR, menuIconPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked

        // Single-finger tap inside top-right menu zone opens M3 Side Sheet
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
                haptics.onSingleTouch(this)
                flashHud()
                onMenuClick()
                return true
            }
            menuTouchDown = false
        }

        // Configurable haptic responses on touch / multitouch gesture engage
        when (action) {
            MotionEvent.ACTION_DOWN -> haptics.onSingleTouch(this)
            MotionEvent.ACTION_POINTER_DOWN -> haptics.onMultitouchFingerAdded(this)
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
        if (prefs.showTouchFeedback) invalidate()
        return true
    }
}
