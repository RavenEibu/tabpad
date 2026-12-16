package com.tabpad.app

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.os.Build
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.color.MaterialColors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

class TouchpadView(
    context: Context,
    private val prefs: TabPadPrefs,
    private val haptics: HapticEngine,
    private val transportProvider: () -> TouchpadTransport,
    private val onMenuClick: () -> Unit,
    private val onExitTutorial: () -> Unit
) : View(context) {

    companion object {
        private const val MAX_X = 4095
        private const val MAX_Y = 2559
        private const val MAX_POINTERS = 10
        private const val MAGIC: Byte = 0x54
        private const val VERSION: Byte = 1
        private const val MEDIA_COUNT: Byte = 0xFE.toByte()
        private const val MEDIA_VOL_UP: Byte = 1
        private const val MEDIA_VOL_DOWN: Byte = 2
        private const val MEDIA_MUTE: Byte = 3

        private const val HUD_HOLD_MS = 2400L
        private const val HUD_FADE_MS = 500L
        private const val PIXEL_SHIFT_INTERVAL_MS = 35000L
        private const val VOL_HUD_FADE_MS = 750L
        private const val VOL_DOUBLE_TAP_MS = 340L
        private const val MAX_RIPPLES = 24
        private const val RIPPLE_DURATION_MS = 520L

        private val SHIFT_X_PATH = floatArrayOf(
            0f, 1f, 2f, 3f, 3f, 3f, 3f, 2f, 1f, 0f, -1f, -2f,
            -3f, -3f, -3f, -3f, -2f, -1f, 0f, 1f, 1f, 0f, -1f, -1f
        )
        private val SHIFT_Y_PATH = floatArrayOf(
            0f, 0f, 0f, 0f, 1f, 2f, 3f, 3f, 3f, 3f, 3f, 3f,
            3f, 2f, 1f, 0f, -1f, -2f, -2f, -2f, -1f, -1f, -1f, 0f
        )

        private val RAINBOW_COLORS = intArrayOf(
            0xFFFF0055.toInt(),
            0xFFFF7A00.toInt(),
            0xFFFFE600.toInt(),
            0xFF00FF66.toInt(),
            0xFF00F0FF.toInt(),
            0xFF5B5BFF.toInt(),
            0xFFC800FF.toInt(),
            0xFFFF0055.toInt()
        )
    }

    private data class GestureCard(val fingers: Int, val title: String, val line1: String, val line2: String)

    private val tutorialCards = listOf(
        GestureCard(1, "1 dedo", "Mover cursor", "Tap = clic izquierdo"),
        GestureCard(2, "2 dedos", "Scroll / Pellizcar zoom", "Tap = clic derecho"),
        GestureCard(3, "3 dedos", "Arriba = Vista general", "Izq/Der = Escritorios"),
        GestureCard(4, "Borde / 4 dedos", "Deslizar = Vol · 2× = Mute", "4 dedos = Escritorio")
    )

    // Pre-allocated hot-path arrays (zero allocations per touch event)
    private val activeIds = IntArray(MAX_POINTERS)
    private val activeScaledX = IntArray(MAX_POINTERS)
    private val activeScaledY = IntArray(MAX_POINTERS)
    private val activeX = FloatArray(MAX_POINTERS)
    private val activeY = FloatArray(MAX_POINTERS)
    private var activeCount = 0

    // Palm rejection pointer tracking (zero allocations)
    private val rejectedPtrs = BooleanArray(64)

    // Pre-allocated RGB ripple ring pool
    private val rippleX = FloatArray(MAX_RIPPLES)
    private val rippleY = FloatArray(MAX_RIPPLES)
    private val rippleStart = LongArray(MAX_RIPPLES)
    private val rippleColor = IntArray(MAX_RIPPLES)
    private var rippleCursor = 0
    private var lastMoveRippleMs = 0L

    private val density = resources.displayMetrics.density
    private val hsvTmp = FloatArray(3)

    // Imperceptible 1px pixel-shift state
    private var pixelShiftIdx = 0
    private var shiftX = 0f
    private var shiftY = 0f

    // Edge volume slider + double-tap mute state
    private var volumeDragging = false
    private var volumeMoved = false
    private var volumeDownY = 0f
    private var volumeLastY = 0f
    private var volumeAccumDy = 0f
    private var volumeThumbY = 0f
    private var volumeLastTapMs = 0L
    private var volumeBadgeText = "VOL +"
    private var volumeHudUntil = 0L

    // Live OpenRGB sync state
    @Volatile var openRgbMode: Int = FrameTransport.ORGB_UNAVAIL
    @Volatile var openRgbColor: Int = Color.parseColor("#00F0FF")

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

    private val rgbBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val rgbGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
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

    private val ledHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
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
        textSize = 13.5f * density
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private val cardBodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 11.2f * density
    }

    private val volTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val volAccentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private var rainbowSweepShader: SweepGradient? = null
    private val shaderMatrix = Matrix()

    private val bezelRect = RectF()
    private val pillRect = RectF()
    private val menuHitRect = RectF()
    private val ledHitRect = RectF()
    private val exitTutRect = RectF()
    private val volBarRect = RectF()
    private val tmpRect = RectF()

    private var menuTouchDown = false
    private var ledTouchDown = false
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

    private val pixelShiftRunnable = object : Runnable {
        override fun run() {
            if (prefs.pixelShiftEnabled) {
                pixelShiftIdx = (pixelShiftIdx + 1) % SHIFT_X_PATH.size
                shiftX = SHIFT_X_PATH[pixelShiftIdx]
                shiftY = SHIFT_Y_PATH[pixelShiftIdx]
                invalidate()
            } else if (shiftX != 0f || shiftY != 0f) {
                shiftX = 0f
                shiftY = 0f
                invalidate()
            }
            postDelayed(this, PIXEL_SHIFT_INTERVAL_MS)
        }
    }

    private val hideVolHudRunnable = Runnable { invalidate() }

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
        postDelayed(pixelShiftRunnable, PIXEL_SHIFT_INTERVAL_MS)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(pixelShiftRunnable)
        removeCallbacks(startFadeRunnable)
        removeCallbacks(hideVolHudRunnable)
        fadeAnimator?.cancel()
        super.onDetachedFromWindow()
    }

    fun updateOpenRgb(mode: Int, r: Int, g: Int, b: Int) {
        openRgbMode = mode
        if (r != 0 || g != 0 || b != 0) {
            openRgbColor = Color.rgb(r, g, b)
        }
        postInvalidate()
    }

    fun resolveThemeColors() {
        if (!prefs.pixelShiftEnabled) {
            shiftX = 0f
            shiftY = 0f
        }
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
            TabPadPrefs.THEME_GAMER -> {
                colBg = Color.BLACK
                colBezel = Color.TRANSPARENT
                colAccent = currentRgbBaseColor(SystemClock.uptimeMillis())
                colText = Color.parseColor("#F1F5F9")
                colSubText = Color.parseColor("#94A3B8")
                colSurface = Color.parseColor("#14161D")
                colCardBg = Color.parseColor("#E0101218")
                colCardBorder = Color.parseColor("#2A2F3E")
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

    private fun isUsingOpenRgbSync(): Boolean {
        return prefs.rgbSyncOpenRgb && openRgbMode != FrameTransport.ORGB_UNAVAIL
    }

    private fun effectiveRgbEffect(): Int {
        if (isUsingOpenRgbSync()) {
            return when (openRgbMode) {
                FrameTransport.ORGB_RAINBOW -> TabPadPrefs.RGB_WAVE
                FrameTransport.ORGB_BREATHING -> TabPadPrefs.RGB_BREATHING
                FrameTransport.ORGB_OFF -> TabPadPrefs.RGB_REACTIVE
                else -> TabPadPrefs.RGB_STATIC
            }
        }
        return prefs.rgbEffect
    }

    private fun rgbSpeedMultiplier(): Float = when (prefs.rgbSpeed) {
        0 -> 0.45f
        2 -> 2.1f
        else -> 1.0f
    }

    private fun rgbBrightnessMultiplier(): Float = when (prefs.rgbBrightness) {
        0 -> 0.42f
        2 -> 1.0f
        else -> 0.72f
    }

    private fun currentRgbBaseColor(nowMs: Long, hueOffset: Float = 0f): Int {
        if (isUsingOpenRgbSync()) {
            if (openRgbMode == FrameTransport.ORGB_RAINBOW) {
                val hue = ((nowMs * 0.06f * rgbSpeedMultiplier()) + hueOffset) % 360f
                hsvTmp[0] = hue; hsvTmp[1] = 0.95f; hsvTmp[2] = 1.0f
                return Color.HSVToColor(hsvTmp)
            }
            return openRgbColor
        }
        val idx = prefs.rgbColorIndex
        return if (idx in TabPadPrefs.RGB_PALETTE.indices) {
            TabPadPrefs.RGB_PALETTE[idx]
        } else {
            val hue = ((nowMs * 0.06f * rgbSpeedMultiplier()) + hueOffset) % 360f
            hsvTmp[0] = hue; hsvTmp[1] = 0.95f; hsvTmp[2] = 1.0f
            Color.HSVToColor(hsvTmp)
        }
    }

    private fun spawnRipple(x: Float, y: Float, fingerIdx: Int) {
        val now = SystemClock.uptimeMillis()
        rippleX[rippleCursor] = x
        rippleY[rippleCursor] = y
        rippleStart[rippleCursor] = now
        val eff = effectiveRgbEffect()
        rippleColor[rippleCursor] = if (eff == TabPadPrefs.RGB_WAVE || (!isUsingOpenRgbSync() && prefs.rgbColorIndex == 6)) {
            hsvTmp[0] = ((now * 0.08f * rgbSpeedMultiplier()) + fingerIdx * 55f) % 360f
            hsvTmp[1] = 0.95f; hsvTmp[2] = 1.0f
            Color.HSVToColor(hsvTmp)
        } else {
            currentRgbBaseColor(now, fingerIdx * 45f)
        }
        rippleCursor = (rippleCursor + 1) % MAX_RIPPLES
    }

    private fun sendMediaAction(action: Byte, badge: String) {
        transportProvider().sendMediaAction(action.toInt() and 0xFF)
        haptics.onSingleTouch(this)
        volumeBadgeText = badge
        volumeHudUntil = SystemClock.uptimeMillis() + VOL_HUD_FADE_MS
        removeCallbacks(hideVolHudRunnable)
        postDelayed(hideVolHudRunnable, VOL_HUD_FADE_MS + 40)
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
        val left = safeInsetLeft + marginPx
        ledHitRect.set(left, top, left + targetPx, top + targetPx)

        val exitW = 152f * density
        val exitH = 40f * density
        val exitLeft = (width - exitW) / 2f
        val exitTop = safeInsetTop + 16f * density
        exitTutRect.set(exitLeft, exitTop, exitLeft + exitW, exitTop + exitH)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) {
            rainbowSweepShader = SweepGradient(w / 2f, h / 2f, RAINBOW_COLORS, null)
        }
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

        val mode = prefs.themeMode
        val isOled = mode == TabPadPrefs.THEME_OLED
        val isGamer = mode == TabPadPrefs.THEME_GAMER
        val inTutorial = prefs.tutorialMode
        val now = SystemClock.uptimeMillis()
        var needsNextFrame = false

        // 1. Trackpad bezel / Gamer RGB border (Gamer canvas interior is ALWAYS pure #000000)
        if (isGamer) {
            needsNextFrame = drawGamerRgb(canvas, now)
        } else if (!isOled) {
            val pad = 12f * density
            bezelRect.set(
                safeInsetLeft + pad + shiftX,
                safeInsetTop + pad + shiftY,
                width - safeInsetRight - pad + shiftX,
                height - safeInsetBottom - pad + shiftY
            )
            canvas.drawRoundRect(bezelRect, 22f * density, 22f * density, bezelPaint)
        }

        // 2. Edge volume strip (left or right side)
        if (prefs.volumeEdgeEnabled) {
            drawVolumeStrip(canvas, now, isOled, isGamer, inTutorial)
        }

        // 3. Finger touch circles
        if (!volumeDragging && (prefs.showTouchFeedback || inTutorial || isGamer)) {
            val r = (if (isGamer) 28f else 24f) * density
            val baseCol = if (isGamer) currentRgbBaseColor(now) else colAccent
            val bright = if (isGamer) rgbBrightnessMultiplier() else 1f
            val eff = effectiveRgbEffect()
            for (i in 0 until activeCount) {
                val c = if (isGamer && (eff == TabPadPrefs.RGB_WAVE || (!isUsingOpenRgbSync() && prefs.rgbColorIndex == 6))) {
                    hsvTmp[0] = ((now * 0.08f * rgbSpeedMultiplier()) + i * 65f) % 360f
                    hsvTmp[1] = 0.95f; hsvTmp[2] = 1.0f
                    Color.HSVToColor(hsvTmp)
                } else {
                    baseCol
                }
                fingerFillPaint.color = c
                fingerFillPaint.alpha = ((if (isGamer) 72 else 52) * bright).roundToInt()
                canvas.drawCircle(activeX[i], activeY[i], r, fingerFillPaint)

                if (inTutorial || isGamer) {
                    fingerStrokePaint.color = c
                    fingerStrokePaint.alpha = ((if (isGamer) 225 else 160) * bright).roundToInt()
                    canvas.drawCircle(activeX[i], activeY[i], r, fingerStrokePaint)
                }
            }
        }

        // 4. Tutorial overlay
        if (inTutorial) {
            if (isGamer) colAccent = currentRgbBaseColor(now)
            drawTutorialOverlay(canvas)
        }

        // 5. TOP-LEFT connection status (full pill fades to tiny hardware LED dot)
        drawTopLeftStatusLed(canvas, isOled, inTutorial)

        // 6. TOP-RIGHT menu icon (···) with imperceptible 1px pixel-shift
        val iconAlpha = when {
            inTutorial -> 0.8f
            isOled -> hudAlpha * 0.48f
            else -> maxOf(hudAlpha * 0.65f, 0.35f)
        }
        if (iconAlpha > 0.01f) {
            menuIconPaint.color = colMenuDot
            menuIconPaint.alpha = (iconAlpha * 255).roundToInt()
            val cx = menuHitRect.centerX() + shiftX
            val cy = menuHitRect.centerY() + shiftY
            val dotR = 2.6f * density
            val gap = 8.5f * density
            canvas.drawCircle(cx - gap, cy, dotR, menuIconPaint)
            canvas.drawCircle(cx, cy, dotR, menuIconPaint)
            canvas.drawCircle(cx + gap, cy, dotR, menuIconPaint)
        }

        if (needsNextFrame) {
            postInvalidateOnAnimation()
        }
    }

    private fun drawTopLeftStatusLed(canvas: Canvas, isOled: Boolean, inTutorial: Boolean) {
        val pillH = 34f * density
        val pillLeft = safeInsetLeft + 18f * density + shiftX
        val pillTop = safeInsetTop + 18f * density + shiftY
        val ledCx = pillLeft + 15f * density
        val ledCy = pillTop + pillH / 2f

        val ledColor = when {
            inTutorial && activeCount > 0 -> colAccent
            isConnected -> Color.parseColor("#22C55E")
            else -> Color.parseColor("#F59E0B")
        }

        val pillAlpha = if (inTutorial) 1f else hudAlpha
        if (pillAlpha > 0.01f) {
            val label = if (inTutorial && activeCount > 0) {
                "$activeCount ${if (activeCount == 1) "dedo" else "dedos"}"
            } else {
                transportProvider().statusLabel()
            }
            val textW = textPaint.measureText(label)
            val pillW = textW + 42f * density
            pillRect.set(pillLeft, pillTop, pillLeft + pillW, pillTop + pillH)

            statusBgPaint.color = colSurface
            statusBgPaint.alpha = (pillAlpha * 225).roundToInt()
            canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, statusBgPaint)

            textPaint.color = colText
            textPaint.alpha = (pillAlpha * 245).roundToInt()
            val fm = textPaint.fontMetrics
            val textY = ledCy - (fm.ascent + fm.descent) / 2f
            canvas.drawText(label, pillLeft + 27f * density, textY, textPaint)
        }

        val ledAlpha = when {
            pillAlpha > 0.2f -> 1f
            isOled -> if (isConnected) 0.42f else 0.72f
            else -> if (isConnected) 0.78f else 0.92f
        }
        ledHaloPaint.color = ledColor
        ledHaloPaint.alpha = (ledAlpha * 68).roundToInt()
        canvas.drawCircle(ledCx, ledCy, 8.5f * density, ledHaloPaint)

        dotPaint.color = ledColor
        dotPaint.alpha = (ledAlpha * 255).roundToInt()
        canvas.drawCircle(ledCx, ledCy, 4f * density, dotPaint)
    }

    private fun drawVolumeStrip(
        canvas: Canvas,
        now: Long,
        isOled: Boolean,
        isGamer: Boolean,
        inTutorial: Boolean
    ) {
        val active = volumeDragging || now < volumeHudUntil
        val idleAlpha = when {
            inTutorial -> 0.45f
            isOled -> hudAlpha * 0.22f
            else -> 0.22f
        }
        val alpha = if (active) 0.92f else idleAlpha
        if (alpha <= 0.01f) return

        val onRight = prefs.volumeEdgeSide == TabPadPrefs.VOL_SIDE_RIGHT
        val trackW = (if (active) 6f else 3f) * density
        val trackX = if (onRight) {
            width - safeInsetRight - 18f * density - trackW + shiftX
        } else {
            safeInsetLeft + 18f * density + shiftX
        }
        val trackTop = height * 0.26f + shiftY
        val trackBottom = height * 0.74f + shiftY
        volBarRect.set(trackX, trackTop, trackX + trackW, trackBottom)

        volTrackPaint.color = if (isGamer) colMenuDot else colSubText
        volTrackPaint.alpha = ((if (active) 75 else 55) * alpha).roundToInt()
        canvas.drawRoundRect(volBarRect, trackW / 2f, trackW / 2f, volTrackPaint)

        if (active) {
            val accent = if (isGamer) currentRgbBaseColor(now) else colAccent
            volAccentPaint.color = accent
            volAccentPaint.alpha = 235

            val thumbCy = volumeThumbY.coerceIn(trackTop + 18f * density, trackBottom - 18f * density)
            val thumbH = 38f * density
            tmpRect.set(trackX - 1f * density, thumbCy - thumbH / 2f, trackX + trackW + 1f * density, thumbCy + thumbH / 2f)
            canvas.drawRoundRect(tmpRect, trackW, trackW, volAccentPaint)

            val tw = textPaint.measureText(volumeBadgeText)
            val bW = tw + 24f * density
            val bH = 32f * density
            val bLeft = if (onRight) trackX - bW - 14f * density else trackX + trackW + 14f * density
            val bTop = (thumbCy - bH / 2f).coerceIn(safeInsetTop + 64f * density, height - safeInsetBottom - bH - 20f * density)
            tmpRect.set(bLeft, bTop, bLeft + bW, bTop + bH)

            statusBgPaint.color = colSurface
            statusBgPaint.alpha = 230
            canvas.drawRoundRect(tmpRect, bH / 2f, bH / 2f, statusBgPaint)

            textPaint.color = accent
            textPaint.alpha = 255
            val fm = textPaint.fontMetrics
            val ty = bTop + bH / 2f - (fm.ascent + fm.descent) / 2f
            canvas.drawText(volumeBadgeText, bLeft + 12f * density, ty, textPaint)
        }
    }

    private fun drawGamerRgb(canvas: Canvas, now: Long): Boolean {
        if (isUsingOpenRgbSync() && openRgbMode == FrameTransport.ORGB_OFF) {
            return false // OpenRGB profile is Off -> stay pure #000000 black
        }
        val effect = effectiveRgbEffect()
        val speed = rgbSpeedMultiplier()
        val bright = rgbBrightnessMultiplier()
        val pad = 10f * density
        val radius = 22f * density
        bezelRect.set(
            safeInsetLeft + pad + shiftX,
            safeInsetTop + pad + shiftY,
            width - safeInsetRight - pad + shiftX,
            height - safeInsetBottom - pad + shiftY
        )

        var keepAnimating = false

        when (effect) {
            TabPadPrefs.RGB_WAVE -> {
                val sweep = rainbowSweepShader
                if (sweep != null) {
                    val angle = (now * 0.075f * speed) % 360f
                    shaderMatrix.setRotate(angle, width / 2f, height / 2f)
                    sweep.setLocalMatrix(shaderMatrix)
                    drawLayeredPerimeter(canvas, radius, sweep, 0, bright)
                }
                keepAnimating = true
            }
            TabPadPrefs.RGB_BREATHING -> {
                val phase = (sin((now * 0.0022 * speed) * PI).toFloat() + 1f) * 0.5f
                val pulse = 0.16f + 0.84f * phase
                val c = currentRgbBaseColor(now)
                drawLayeredPerimeter(canvas, radius, null, c, bright * pulse)
                keepAnimating = true
            }
            TabPadPrefs.RGB_STATIC -> {
                val c = currentRgbBaseColor(now)
                drawLayeredPerimeter(canvas, radius, null, c, bright)
                if (!isUsingOpenRgbSync() && prefs.rgbColorIndex == 6) keepAnimating = true
            }
            TabPadPrefs.RGB_REACTIVE -> {
                if (activeCount > 0) {
                    val c = currentRgbBaseColor(now)
                    drawLayeredPerimeter(canvas, radius, null, c, bright * 0.7f)
                }
            }
        }

        val maxR = (if (effect == TabPadPrefs.RGB_REACTIVE) 115f else 72f) * density
        for (i in 0 until MAX_RIPPLES) {
            val t0 = rippleStart[i]
            if (t0 == 0L) continue
            val age = now - t0
            if (age < 0L || age >= RIPPLE_DURATION_MS) {
                rippleStart[i] = 0L
                continue
            }
            val frac = age.toFloat() / RIPPLE_DURATION_MS
            val ease = 1f - (1f - frac) * (1f - frac)
            val rad = (18f * density) + maxR * ease
            val alpha = ((1f - frac) * (if (effect == TabPadPrefs.RGB_REACTIVE) 235 else 155) * bright).roundToInt()

            ripplePaint.color = rippleColor[i]
            ripplePaint.alpha = alpha
            ripplePaint.strokeWidth = (3.5f * (1f - frac * 0.6f)) * density
            canvas.drawCircle(rippleX[i], rippleY[i], rad, ripplePaint)
            keepAnimating = true
        }

        return keepAnimating
    }

    private fun drawLayeredPerimeter(
        canvas: Canvas,
        radius: Float,
        shader: SweepGradient?,
        solidColor: Int,
        intensity: Float
    ) {
        rgbGlowPaint.shader = shader
        rgbBorderPaint.shader = shader
        if (shader == null) {
            rgbGlowPaint.color = solidColor
            rgbBorderPaint.color = solidColor
        }

        rgbGlowPaint.strokeWidth = 18f * density
        rgbGlowPaint.alpha = (38 * intensity).roundToInt().coerceIn(0, 255)
        canvas.drawRoundRect(bezelRect, radius, radius, rgbGlowPaint)

        rgbGlowPaint.strokeWidth = 8f * density
        rgbGlowPaint.alpha = (95 * intensity).roundToInt().coerceIn(0, 255)
        canvas.drawRoundRect(bezelRect, radius, radius, rgbGlowPaint)

        rgbBorderPaint.strokeWidth = 2.6f * density
        rgbBorderPaint.alpha = (245 * intensity).roundToInt().coerceIn(0, 255)
        canvas.drawRoundRect(bezelRect, radius, radius, rgbBorderPaint)
    }

    private fun drawTutorialOverlay(canvas: Canvas) {
        cardBgPaint.color = colSurface
        cardBgPaint.alpha = 235
        cardBorderPaint.color = colCardBorder
        cardBorderPaint.strokeWidth = 1.5f * density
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

            val highlighted = (c.fingers == 4 && (volumeDragging || activeCount >= 4)) ||
                (!volumeDragging && activeCount == c.fingers)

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

    private fun palmMajorThresholdPx(): Float = when (prefs.palmSensitivity) {
        0 -> 58f * density
        2 -> 32f * density
        else -> 44f * density
    }

    private fun bottomDeadZonePx(): Float = when (prefs.bottomDeadZone) {
        1 -> 28f * density
        2 -> 52f * density
        else -> 0f
    }

    private fun isInVolumeStrip(x: Float, y: Float): Boolean {
        val topGuardY = safeInsetTop + 66f * density
        if (y < topGuardY) return false
        val stripW = 46f * density
        return if (prefs.volumeEdgeSide == TabPadPrefs.VOL_SIDE_RIGHT) {
            x >= width - safeInsetRight - stripW
        } else {
            x <= safeInsetLeft + stripW
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked

        if (action == MotionEvent.ACTION_DOWN) {
            requestUnbufferedDispatch(event)
            rejectedPtrs.fill(false)
        }

        // 1. Exit tutorial button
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
                ) return true
                if (action == MotionEvent.ACTION_UP && exitTutRect.contains(event.x, event.y)) {
                    exitTutTouchDown = false
                    haptics.onSingleTouch(this)
                    onExitTutorial()
                    return true
                }
                exitTutTouchDown = false
            }
        }

        // 1b. Single-finger tap on top-left status LED pops open connection + latency pill
        if (action == MotionEvent.ACTION_DOWN && event.pointerCount == 1 &&
            ledHitRect.contains(event.x, event.y)
        ) {
            ledTouchDown = true
            return true
        }
        if (ledTouchDown) {
            if (action == MotionEvent.ACTION_MOVE && event.pointerCount == 1 &&
                ledHitRect.contains(event.x, event.y)
            ) return true
            if (action == MotionEvent.ACTION_UP && ledHitRect.contains(event.x, event.y)) {
                ledTouchDown = false
                haptics.onSingleTouch(this)
                flashHud()
                return true
            }
            ledTouchDown = false
        }

        // 2. Top-right menu button
        if (action == MotionEvent.ACTION_DOWN && event.pointerCount == 1 &&
            menuHitRect.contains(event.x, event.y)
        ) {
            menuTouchDown = true
            return true
        }
        if (menuTouchDown) {
            if (action == MotionEvent.ACTION_MOVE && event.pointerCount == 1 &&
                menuHitRect.contains(event.x, event.y)
            ) return true
            if (action == MotionEvent.ACTION_UP && menuHitRect.contains(event.x, event.y)) {
                menuTouchDown = false
                haptics.onSingleTouch(this)
                flashHud()
                onMenuClick()
                return true
            }
            menuTouchDown = false
        }

        // 3. Edge volume slide + double-tap Mute
        if (prefs.volumeEdgeEnabled) {
            if (action == MotionEvent.ACTION_DOWN && event.pointerCount == 1 &&
                isInVolumeStrip(event.x, event.y)
            ) {
                volumeDragging = true
                volumeMoved = false
                volumeDownY = event.y
                volumeLastY = event.y
                volumeThumbY = event.y
                volumeAccumDy = 0f
                volumeHudUntil = SystemClock.uptimeMillis() + VOL_HUD_FADE_MS
                haptics.onSingleTouch(this)
                invalidate()
                return true
            }

            if (volumeDragging) {
                if (action == MotionEvent.ACTION_POINTER_DOWN) {
                    volumeDragging = false
                } else if (action == MotionEvent.ACTION_MOVE && event.pointerCount == 1) {
                    val dy = event.y - volumeLastY
                    volumeLastY = event.y
                    volumeThumbY = event.y
                    if (abs(event.y - volumeDownY) > 10f * density) {
                        volumeMoved = true
                    }
                    volumeAccumDy += dy
                    val stepPx = 22f * density
                    while (volumeAccumDy <= -stepPx) {
                        volumeAccumDy += stepPx
                        sendMediaAction(MEDIA_VOL_UP, "VOL +")
                    }
                    while (volumeAccumDy >= stepPx) {
                        volumeAccumDy -= stepPx
                        sendMediaAction(MEDIA_VOL_DOWN, "VOL −")
                    }
                    volumeHudUntil = SystemClock.uptimeMillis() + VOL_HUD_FADE_MS
                    invalidate()
                    return true
                } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    volumeDragging = false
                    val now = SystemClock.uptimeMillis()
                    if (action == MotionEvent.ACTION_UP && !volumeMoved) {
                        if (now - volumeLastTapMs <= VOL_DOUBLE_TAP_MS) {
                            volumeLastTapMs = 0L
                            sendMediaAction(MEDIA_MUTE, "MUTE")
                        } else {
                            volumeLastTapMs = now
                        }
                    }
                    volumeHudUntil = now + VOL_HUD_FADE_MS
                    removeCallbacks(hideVolHudRunnable)
                    postDelayed(hideVolHudRunnable, VOL_HUD_FADE_MS + 40)
                    invalidate()
                    return true
                }
            }
        }

        // 4. Palm rejection & bottom dead-zone check on pointer down / move
        val deadBottomY = height - safeInsetBottom - bottomDeadZonePx()
        val palmThreshold = palmMajorThresholdPx()

        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
            val idx = event.actionIndex
            val pid = event.getPointerId(idx)
            if (pid in rejectedPtrs.indices) {
                val isPalm = prefs.palmRejectionEnabled && (
                    event.getToolType(idx) == 5 ||
                        event.getTouchMajor(idx) > palmThreshold
                    )
                val isDeadZone = bottomDeadZonePx() > 0f && event.getY(idx) >= deadBottomY
                if (isPalm || isDeadZone) {
                    rejectedPtrs[pid] = true
                }
            }
        } else if (action == MotionEvent.ACTION_MOVE && prefs.palmRejectionEnabled) {
            for (i in 0 until event.pointerCount) {
                val pid = event.getPointerId(i)
                if (pid in rejectedPtrs.indices && !rejectedPtrs[pid]) {
                    if (event.getToolType(i) == 5 ||
                        event.getTouchMajor(i) > palmThreshold
                    ) {
                        rejectedPtrs[pid] = true
                    }
                }
            }
        }

        val upIndex = if (action == MotionEvent.ACTION_POINTER_UP) event.actionIndex else -1
        val isAllUp = (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL)

        val w = width.coerceAtLeast(1).toFloat()
        val h = height.coerceAtLeast(1).toFloat()
        val count = if (isAllUp) 0 else event.pointerCount.coerceAtMost(MAX_POINTERS)

        val prevValidCount = activeCount
        var outCount = 0

        for (i in 0 until count) {
            if (i == upIndex) continue
            val pid = event.getPointerId(i)
            if (pid in rejectedPtrs.indices && rejectedPtrs[pid]) continue

            val px = event.getX(i).coerceIn(0f, w)
            val py = event.getY(i).coerceIn(0f, h)
            activeX[outCount] = px
            activeY[outCount] = py
            activeIds[outCount] = pid
            activeScaledX[outCount] = ((px / w) * MAX_X).roundToInt().coerceIn(0, MAX_X)
            activeScaledY[outCount] = ((py / h) * MAX_Y).roundToInt().coerceIn(0, MAX_Y)
            outCount++
        }

        if (upIndex >= 0) {
            val liftedId = event.getPointerId(upIndex)
            if (liftedId in rejectedPtrs.indices) rejectedPtrs[liftedId] = false
        }
        if (isAllUp) {
            rejectedPtrs.fill(false)
        }

        // Trigger haptics only for non-rejected touches
        if (outCount > prevValidCount) {
            if (prevValidCount == 0 && outCount == 1) {
                haptics.onSingleTouch(this)
            } else if (outCount > 1) {
                haptics.onMultitouchFingerAdded(this)
            }
        }

        activeCount = outCount
        val isMoveOnly = (action == MotionEvent.ACTION_MOVE && outCount == prevValidCount)
        transportProvider().sendTouchFrame(outCount, activeIds, activeScaledX, activeScaledY, isMoveOnly)

        val isGamer = prefs.themeMode == TabPadPrefs.THEME_GAMER
        if (isGamer && outCount > 0) {
            val now = SystemClock.uptimeMillis()
            if (outCount > prevValidCount) {
                spawnRipple(activeX[outCount - 1], activeY[outCount - 1], outCount - 1)
            } else if (action == MotionEvent.ACTION_MOVE && now - lastMoveRippleMs >= 55L) {
                lastMoveRippleMs = now
                for (i in 0 until outCount.coerceAtMost(4)) {
                    spawnRipple(activeX[i], activeY[i], i)
                }
            }
        }

        if (prefs.showTouchFeedback || prefs.tutorialMode || isGamer) {
            invalidate()
        }
        return true
    }
}
