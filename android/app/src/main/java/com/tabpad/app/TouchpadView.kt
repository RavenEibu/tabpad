package com.tabpad.app

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.view.MotionEvent
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.color.MaterialColors
import kotlin.math.roundToInt

class TouchpadView(
    context: Context,
    private val prefs: TabPadPrefs,
    private val haptics: HapticEngine,
    private val transport: FrameTransport,
    private val onMenuClick: () -> Unit,
    private val onExitTutorial: () -> Unit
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

    private data class GestureCard(val fingers: Int, val title: String, val line1: String, val line2: String)

    private val tutorialCards = listOf(
        GestureCard(1, "1 dedo", "Mover cursor", "Tap = clic izquierdo"),
        GestureCard(2, "2 dedos", "Scroll / Pellizcar zoom", "Tap = clic derecho"),
        GestureCard(3, "3 dedos", "Arriba = Vista general", "Izq/Der = Escritorios"),
        GestureCard(4, "4 dedos", "Gestos extendidos", "de escritorio")
    )

    // Pre-allocated hot-path arrays (zero allocations per touch event)
    private val packetBuf = ByteArray(FrameTransport.MAX_PACKET_SIZE)
    private val activeX = FloatArray(MAX_POINTERS)
    private val activeY = FloatArray(MAX_POINTERS)
    private var activeCount = 0

    private val density = resources.displayMetrics.density

    // Theme colors
    private var colBg = Color.BLACK
    private var colBezel = Color.TRANSPARENT
    private var colAccent = Color.parseColor("#60A5FA")
    private var colText = Color.parseColor("#CBD5E1")
    private var colSubText = Color.parseColor("#94A3B8")
    private var colSurface = Color.parseColor("#181A20")
    private var colCardBg = Color.parseColor("#CC181B24")
    private var colCardBorder = Color.parseColor("#2A3040")
    private var colMenuDot = Color.WHITE

    private val bezelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
    }

    private val fingerFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val fingerStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }

    private val statusBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 13f * density
        textAlign = Paint.Align.LEFT
    }

    private val menuIconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val cardBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val cardBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
    }

    private val cardTitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 14f * density
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private val cardBodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 11.5f * density
    }

    private val bezelRect = RectF()
    private val pillRect = RectF()
    private val menuHitRect = RectF()
    private val exitTutRect = RectF()
    private val tmpRect = RectF()

    private var menuTouchDown = false
    private var exitTutTouchDown = false
    private var safeInsetTop = 0f
    private var safeInsetRight = 0f
    private var safeInsetLeft = 0f
    private var safeInsetBottom = 0f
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
        isFocusable = true
        isFocusableInTouchMode = true
        resolveThemeColors()

        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            val cut = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            safeInsetTop = cut.top.toFloat()
            safeInsetRight = cut.right.toFloat()
            safeInsetLeft = cut.left.toFloat()
            safeInsetBottom = cut.bottom.toFloat()
            updateHitRects()
            insets
        }
        flashHud()
    }

    fun resolveThemeColors() {
        when (prefs.themeMode) {
            TabPadPrefs.THEME_OLED -> {
                colBg = Color.BLACK
                colBezel = Color.TRANSPARENT
                colAccent = Color.parseColor("#60A5FA")
                colText = Color.parseColor("#CBD5E1")
                colSubText = Color.parseColor("#94A3B8")
                colSurface = Color.parseColor("#181A20")
                colCardBg = Color.parseColor("#D912141A")
                colCardBorder = Color.parseColor("#2A3040")
                colMenuDot = Color.WHITE
            }
            TabPadPrefs.THEME_DARK -> {
                colBg = Color.parseColor("#12141A")
                colBezel = Color.parseColor("#262B38")
                colAccent = Color.parseColor("#60A5FA")
                colText = Color.parseColor("#E2E8F0")
                colSubText = Color.parseColor("#94A3B8")
                colSurface = Color.parseColor("#1E222D")
                colCardBg = Color.parseColor("#E61B1F2A")
                colCardBorder = Color.parseColor("#2E3548")
                colMenuDot = Color.parseColor("#CBD5E1")
            }
            else -> {
                val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                    Configuration.UI_MODE_NIGHT_YES
                val defaultBg = if (isNight) Color.parseColor("#14161D") else Color.parseColor("#EEF1F6")
                val defaultSurface = if (isNight) Color.parseColor("#1F232E") else Color.parseColor("#FFFFFF")
                val defaultText = if (isNight) Color.parseColor("#E2E8F0") else Color.parseColor("#0F172A")
                val defaultSub = if (isNight) Color.parseColor("#94A3B8") else Color.parseColor("#475569")
                val defaultBezel = if (isNight) Color.parseColor("#2D3343") else Color.parseColor("#CBD5E1")
                val defaultAccent = if (isNight) Color.parseColor("#60A5FA") else Color.parseColor("#2563EB")

                colBg = MaterialColors.getColor(this, com.google.android.material.R.attr.colorSurface, defaultBg)
                colSurface = MaterialColors.getColor(this, com.google.android.material.R.attr.colorSurfaceContainerHigh, defaultSurface)
                colText = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurface, defaultText)
                colSubText = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant, defaultSub)
                colBezel = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOutlineVariant, defaultBezel)
                colAccent = MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary, defaultAccent)
                colCardBg = colSurface
                colCardBorder = colBezel
                colMenuDot = colText
            }
        }
        setBackgroundColor(colBg)
        bezelPaint.color = colBezel
        statusBgPaint.color = colSurface
        textPaint.color = colText
        menuIconPaint.color = colMenuDot
        fingerFillPaint.color = colAccent
        fingerFillPaint.alpha = 52
        fingerStrokePaint.color = colAccent
        fingerStrokePaint.alpha = 160
        invalidate()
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

    private fun updateHitRects() {
        val targetPx = 56f * density
        val marginPx = 10f * density
        val right = width - safeInsetRight - marginPx
        val top = safeInsetTop + marginPx
        menuHitRect.set(right - targetPx, top, right, top + targetPx)

        val exitW = 152f * density
        val exitH = 42f * density
        val exitLeft = safeInsetLeft + 18f * density
        val exitTop = safeInsetTop + 16f * density
        exitTutRect.set(exitLeft, exitTop, exitLeft + exitW, exitTop + exitH)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        updateHitRects()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            systemGestureExclusionRects = listOf(Rect(0, 0, width, height))
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val isOled = prefs.themeMode == TabPadPrefs.THEME_OLED
        val inTutorial = prefs.tutorialMode

        // Subtle physical-trackpad bezel in No-OLED and System modes
        if (!isOled) {
            val pad = 12f * density
            bezelRect.set(
                safeInsetLeft + pad,
                safeInsetTop + pad,
                width - safeInsetRight - pad,
                height - safeInsetBottom - pad
            )
            canvas.drawRoundRect(bezelRect, 22f * density, 22f * density, bezelPaint)
        }

        // Finger touch circles (when enabled OR in tutorial mode)
        if (prefs.showTouchFeedback || inTutorial) {
            val r = 24f * density
            for (i in 0 until activeCount) {
                canvas.drawCircle(activeX[i], activeY[i], r, fingerFillPaint)
                if (inTutorial) {
                    canvas.drawCircle(activeX[i], activeY[i], r, fingerStrokePaint)
                }
            }
        }

        // Tutorial overlay (non-blocking, live gesture highlight)
        if (inTutorial) {
            drawTutorialOverlay(canvas)
        }

        // Status pill (fades out in OLED mode; stays subtle or fades in non-OLED)
        val effectiveHudAlpha = if (inTutorial) 1f else hudAlpha
        if (effectiveHudAlpha > 0.01f) {
            val label = if (inTutorial) {
                if (activeCount > 0) "Modo tutorial · $activeCount ${if (activeCount == 1) "dedo" else "dedos"}"
                else "Modo tutorial · Probá cualquier gesto"
            } else {
                if (isConnected) "USB · Conectado" else "Esperando PC..."
            }
            val textW = textPaint.measureText(label)
            val pillH = 36f * density
            val pillW = textW + 44f * density
            val pillLeft = (width - pillW) / 2f
            val pillTop = safeInsetTop + 18f * density
            pillRect.set(pillLeft, pillTop, pillLeft + pillW, pillTop + pillH)

            statusBgPaint.color = colSurface
            statusBgPaint.alpha = (effectiveHudAlpha * 230).roundToInt()
            canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, statusBgPaint)

            dotPaint.color = when {
                inTutorial && activeCount > 0 -> colAccent
                isConnected -> Color.parseColor("#22C55E")
                else -> Color.parseColor("#F59E0B")
            }
            dotPaint.alpha = (effectiveHudAlpha * 255).roundToInt()
            canvas.drawCircle(pillLeft + 16f * density, pillTop + pillH / 2f, 4.5f * density, dotPaint)

            textPaint.color = colText
            textPaint.alpha = (effectiveHudAlpha * 245).roundToInt()
            val fm = textPaint.fontMetrics
            val textY = pillTop + pillH / 2f - (fm.ascent + fm.descent) / 2f
            canvas.drawText(label, pillLeft + 28f * density, textY, textPaint)
        }

        // Menu icon (···): fades completely to 0% in OLED mode, stays subtle in No-OLED / System / Tutorial
        val iconAlpha = when {
            inTutorial -> 0.75f
            isOled -> hudAlpha * 0.45f
            else -> maxOf(hudAlpha * 0.65f, 0.35f)
        }
        if (iconAlpha > 0.01f) {
            menuIconPaint.color = colMenuDot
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

    private fun drawTutorialOverlay(canvas: Canvas) {
        // Top-left Exit Tutorial pill button
        cardBgPaint.color = colSurface
        cardBgPaint.alpha = 235
        cardBorderPaint.color = colCardBorder
        cardBorderPaint.alpha = 220
        canvas.drawRoundRect(exitTutRect, exitTutRect.height() / 2f, exitTutRect.height() / 2f, cardBgPaint)
        canvas.drawRoundRect(exitTutRect, exitTutRect.height() / 2f, exitTutRect.height() / 2f, cardBorderPaint)

        textPaint.color = colText
        textPaint.alpha = 255
        val exitLabel = "✕  Salir tutorial"
        val exitTw = textPaint.measureText(exitLabel)
        val fmExit = textPaint.fontMetrics
        val exitY = exitTutRect.centerY() - (fmExit.ascent + fmExit.descent) / 2f
        canvas.drawText(exitLabel, exitTutRect.centerX() - exitTw / 2f, exitY, textPaint)

        // 4 live-highlighted gesture cards at the bottom
        val marginH = 22f * density + safeInsetLeft
        val gap = 12f * density
        val availW = (width - marginH * 2f).coerceAtLeast(200f)
        val cardW = (availW - gap * 3f) / 4f
        val cardH = 92f * density
        val cardBottom = height - safeInsetBottom - 22f * density
        val cardTop = cardBottom - cardH

        for (i in tutorialCards.indices) {
            val c = tutorialCards[i]
            val left = marginH + i * (cardW + gap)
            tmpRect.set(left, cardTop, left + cardW, cardBottom)

            val highlighted = (activeCount == c.fingers) || (c.fingers == 4 && activeCount >= 4)

            cardBgPaint.color = colCardBg
            cardBgPaint.alpha = if (highlighted) 245 else 210
            canvas.drawRoundRect(tmpRect, 16f * density, 16f * density, cardBgPaint)

            cardBorderPaint.color = if (highlighted) colAccent else colCardBorder
            cardBorderPaint.strokeWidth = if (highlighted) 2.5f * density else 1.2f * density
            cardBorderPaint.alpha = if (highlighted) 255 else 180
            canvas.drawRoundRect(tmpRect, 16f * density, 16f * density, cardBorderPaint)

            val padX = 14f * density
            cardTitlePaint.color = if (highlighted) colAccent else colText
            canvas.drawText(c.title, left + padX, cardTop + 28f * density, cardTitlePaint)

            cardBodyPaint.color = colSubText
            canvas.drawText(c.line1, left + padX, cardTop + 52f * density, cardBodyPaint)
            canvas.drawText(c.line2, left + padX, cardTop + 72f * density, cardBodyPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked

        // Disable Android VSYNC touch buffering for minimum possible input latency
        if (action == MotionEvent.ACTION_DOWN) {
            requestUnbufferedDispatch(event)
        }

        // Single-finger tap on Exit Tutorial button
        if (prefs.tutorialMode) {
            if (action == MotionEvent.ACTION_DOWN && event.pointerCount == 1 &&
                exitTutRect.contains(event.x, event.y)
            ) {
                exitTutTouchDown = true
                return true
            }
            if (exitTutTouchDown) {
                if (action == MotionEvent.ACTION_MOVE && event.pointerCount == 1 &&
                    exitTutRect.contains(event.x, event.y)
                ) {
                    return true
                }
                if (action == MotionEvent.ACTION_UP && exitTutRect.contains(event.x, event.y)) {
                    exitTutTouchDown = false
                    haptics.onSingleTouch(this)
                    onExitTutorial()
                    return true
                }
                exitTutTouchDown = false
            }
        }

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

        // Configurable haptic feedback
        when (action) {
            MotionEvent.ACTION_DOWN -> haptics.onSingleTouch(this)
            MotionEvent.ACTION_POINTER_DOWN -> haptics.onMultitouchFingerAdded(this)
        }

        val upIndex = if (action == MotionEvent.ACTION_POINTER_UP) event.actionIndex else -1
        val isAllUp = (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL)

        val w = width.coerceAtLeast(1).toFloat()
        val h = height.coerceAtLeast(1).toFloat()
        val count = if (isAllUp) 0 else event.pointerCount.coerceAtMost(MAX_POINTERS)

        var outCount = 0
        var offset = 4

        for (i in 0 until count) {
            if (i == upIndex) continue
            val px = event.getX(i).coerceIn(0f, w)
            val py = event.getY(i).coerceIn(0f, h)
            activeX[outCount] = px
            activeY[outCount] = py

            val pid = event.getPointerId(i)
            val ix = ((px / w) * MAX_X).roundToInt().coerceIn(0, MAX_X)
            val iy = ((py / h) * MAX_Y).roundToInt().coerceIn(0, MAX_Y)

            // Write int32_le id, uint16_le x, uint16_le y directly into pre-allocated buffer
            packetBuf[offset] = (pid and 0xFF).toByte()
            packetBuf[offset + 1] = ((pid ushr 8) and 0xFF).toByte()
            packetBuf[offset + 2] = ((pid ushr 16) and 0xFF).toByte()
            packetBuf[offset + 3] = ((pid ushr 24) and 0xFF).toByte()
            packetBuf[offset + 4] = (ix and 0xFF).toByte()
            packetBuf[offset + 5] = ((ix ushr 8) and 0xFF).toByte()
            packetBuf[offset + 6] = (iy and 0xFF).toByte()
            packetBuf[offset + 7] = ((iy ushr 8) and 0xFF).toByte()
            offset += 8
            outCount++
        }

        activeCount = outCount
        packetBuf[0] = MAGIC
        packetBuf[1] = VERSION
        packetBuf[2] = outCount.toByte()
        packetBuf[3] = 0

        val isMoveOnly = (action == MotionEvent.ACTION_MOVE)
        transport.enqueue(packetBuf, offset, isMoveOnly)

        if (prefs.showTouchFeedback || prefs.tutorialMode) {
            invalidate()
        }
        return true
    }
}
