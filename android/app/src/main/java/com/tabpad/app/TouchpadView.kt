package com.tabpad.app

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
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
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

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
        private const val MEDIA_COUNT: Byte = 0xFE.toByte()
        private const val MEDIA_VOL_UP: Byte = 1
        private const val MEDIA_VOL_DOWN: Byte = 2

        private const val HUD_HOLD_MS = 2600L
        private const val HUD_FADE_MS = 450L
        private const val PIXEL_SHIFT_INTERVAL_MS = 20000L
        private const val VOL_HUD_FADE_MS = 750L
        private const val MAX_RIPPLES = 24
        private const val RIPPLE_DURATION_MS = 520L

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
        GestureCard(4, "Borde izq. / 4d", "Deslizar izq = Volumen", "4 dedos = Escritorio")
    )

    // Pre-allocated hot-path arrays (zero allocations per touch event)
    private val packetBuf = ByteArray(FrameTransport.MAX_PACKET_SIZE)
    private val mediaBuf = ByteArray(4)
    private val activeX = FloatArray(MAX_POINTERS)
    private val activeY = FloatArray(MAX_POINTERS)
    private var activeCount = 0

    // Pre-allocated RGB ripple ring pool
    private val rippleX = FloatArray(MAX_RIPPLES)
    private val rippleY = FloatArray(MAX_RIPPLES)
    private val rippleStart = LongArray(MAX_RIPPLES)
    private val rippleColor = IntArray(MAX_RIPPLES)
    private var rippleCursor = 0
    private var lastMoveRippleMs = 0L

    private val density = resources.displayMetrics.density
    private val hsvTmp = FloatArray(3)

    // Anti-burn-in pixel shift state
    private var pixelShiftStep = 0
    private var shiftX = 0f
    private var shiftY = 0f

    // Left-edge volume slide state
    private var volumeDragging = false
    private var volumeLastY = 0f
    private var volumeAccumDy = 0f
    private var volumeThumbY = 0f
    private var volumeLastDir = 0 // +1 up, -1 down
    private var volumeHudUntil = 0L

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

    private val rgbFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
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
    private var rainbowLinearShader: LinearGradient? = null
    private val shaderMatrix = Matrix()

    private val bezelRect = RectF()
    private val pillRect = RectF()
    private val menuHitRect = RectF()
    private val exitTutRect = RectF()
    private val volBarRect = RectF()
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

    private val pixelShiftRunnable = object : Runnable {
        override fun run() {
            if (prefs.pixelShiftEnabled) {
                pixelShiftStep++
                val maxShift = 5f * density
                shiftX = (sin(pixelShiftStep * 0.73) * maxShift).toFloat()
                shiftY = (cos(pixelShiftStep * 0.47) * maxShift).toFloat()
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
        mediaBuf[0] = MAGIC
        mediaBuf[1] = VERSION
        mediaBuf[2] = MEDIA_COUNT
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
                colSurface = Color.parseColor("#161820")
                colCardBg = Color.parseColor("#E011131A")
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
        val idx = prefs.rgbColorIndex
        return if (idx in TabPadPrefs.RGB_PALETTE.indices) {
            TabPadPrefs.RGB_PALETTE[idx]
        } else {
            val hue = ((nowMs * 0.06f * rgbSpeedMultiplier()) + hueOffset) % 360f
            hsvTmp[0] = hue
            hsvTmp[1] = 0.95f
            hsvTmp[2] = 1.0f
            Color.HSVToColor(hsvTmp)
        }
    }

    private fun spawnRipple(x: Float, y: Float, fingerIdx: Int) {
        val now = SystemClock.uptimeMillis()
        rippleX[rippleCursor] = x
        rippleY[rippleCursor] = y
        rippleStart[rippleCursor] = now
        rippleColor[rippleCursor] = if (prefs.rgbEffect == TabPadPrefs.RGB_WAVE || prefs.rgbColorIndex == 6) {
            hsvTmp[0] = ((now * 0.08f * rgbSpeedMultiplier()) + fingerIdx * 55f) % 360f
            hsvTmp[1] = 0.95f
            hsvTmp[2] = 1.0f
            Color.HSVToColor(hsvTmp)
        } else {
            currentRgbBaseColor(now, fingerIdx * 45f)
        }
        rippleCursor = (rippleCursor + 1) % MAX_RIPPLES
    }

    private fun sendVolumeStep(up: Boolean) {
        mediaBuf[3] = if (up) MEDIA_VOL_UP else MEDIA_VOL_DOWN
        transport.enqueue(mediaBuf, 4, isMoveOnly = false)
        haptics.onSingleTouch(this)
        volumeLastDir = if (up) 1 else -1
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

        // Exit tutorial button centered at top (leaving top-left free for connection pill)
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
            rainbowLinearShader = LinearGradient(
                0f, 0f, w.toFloat(), h.toFloat(),
                RAINBOW_COLORS, null, Shader.TileMode.MIRROR
            )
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

        // 1. Trackpad bezel / Gamer RGB (border-only or full-screen RGB)
        if (isGamer) {
            needsNextFrame = drawGamerRgb(canvas, now)
        } else if (!isOled) {
            val pad = 12f * density
            bezelRect.set(
                safeInsetLeft + pad + shiftX * 0.4f,
                safeInsetTop + pad + shiftY * 0.4f,
                width - safeInsetRight - pad + shiftX * 0.4f,
                height - safeInsetBottom - pad + shiftY * 0.4f
            )
            canvas.drawRoundRect(bezelRect, 22f * density, 22f * density, bezelPaint)
        }

        // 2. Subtle left-edge volume strip indicator (fades in OLED, subtle in non-OLED, glows while dragging)
        if (prefs.volumeEdgeEnabled) {
            drawLeftVolumeStrip(canvas, now, isOled, isGamer, inTutorial)
        }

        // 3. Finger touch circles
        if (!volumeDragging && (prefs.showTouchFeedback || inTutorial || isGamer)) {
            val r = (if (isGamer) 28f else 24f) * density
            val baseCol = if (isGamer) currentRgbBaseColor(now) else colAccent
            val bright = if (isGamer) rgbBrightnessMultiplier() else 1f
            for (i in 0 until activeCount) {
                val c = if (isGamer && (prefs.rgbEffect == TabPadPrefs.RGB_WAVE || prefs.rgbColorIndex == 6)) {
                    hsvTmp[0] = ((now * 0.08f * rgbSpeedMultiplier()) + i * 65f) % 360f
                    hsvTmp[1] = 0.95f
                    hsvTmp[2] = 1.0f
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

        // 5. Connection status pill on the TOP-LEFT (with OLED pixel shift)
        val effectiveHudAlpha = when {
            inTutorial -> 1f
            isOled -> hudAlpha
            else -> maxOf(hudAlpha, 0.85f)
        }
        if (effectiveHudAlpha > 0.01f) {
            val label = if (inTutorial && activeCount > 0) {
                "$activeCount ${if (activeCount == 1) "dedo" else "dedos"}"
            } else if (isConnected) {
                "USB · Conectado"
            } else {
                "Esperando PC..."
            }
            val textW = textPaint.measureText(label)
            val pillH = 34f * density
            val pillW = textW + 42f * density
            val pillLeft = safeInsetLeft + 18f * density + shiftX
            val pillTop = safeInsetTop + 18f * density + shiftY
            pillRect.set(pillLeft, pillTop, pillLeft + pillW, pillTop + pillH)

            statusBgPaint.color = colSurface
            statusBgPaint.alpha = (effectiveHudAlpha * 225).roundToInt()
            canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, statusBgPaint)

            dotPaint.color = when {
                inTutorial && activeCount > 0 -> colAccent
                isConnected -> Color.parseColor("#22C55E")
                else -> Color.parseColor("#F59E0B")
            }
            dotPaint.alpha = (effectiveHudAlpha * 255).roundToInt()
            canvas.drawCircle(pillLeft + 15f * density, pillTop + pillH / 2f, 4.2f * density, dotPaint)

            textPaint.color = colText
            textPaint.alpha = (effectiveHudAlpha * 245).roundToInt()
            val fm = textPaint.fontMetrics
            val textY = pillTop + pillH / 2f - (fm.ascent + fm.descent) / 2f
            canvas.drawText(label, pillLeft + 27f * density, textY, textPaint)
        }

        // 6. Menu icon (···) on TOP-RIGHT (with OLED pixel shift)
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

    private fun drawLeftVolumeStrip(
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

        val trackW = (if (active) 6f else 3f) * density
        val trackX = safeInsetLeft + 18f * density + shiftX * 0.5f
        val trackTop = height * 0.26f + shiftY * 0.5f
        val trackBottom = height * 0.74f + shiftY * 0.5f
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

            // Crisp floating "VOL +" / "VOL −" badge beside the left slider
            val volLabel = if (volumeLastDir >= 0) "VOL +" else "VOL −"
            val tw = textPaint.measureText(volLabel)
            val bW = tw + 24f * density
            val bH = 32f * density
            val bLeft = trackX + 18f * density
            val bTop = (thumbCy - bH / 2f).coerceIn(safeInsetTop + 64f * density, height - safeInsetBottom - bH - 20f * density)
            tmpRect.set(bLeft, bTop, bLeft + bW, bTop + bH)

            statusBgPaint.color = colSurface
            statusBgPaint.alpha = 230
            canvas.drawRoundRect(tmpRect, bH / 2f, bH / 2f, statusBgPaint)

            textPaint.color = accent
            textPaint.alpha = 255
            val fm = textPaint.fontMetrics
            val ty = bTop + bH / 2f - (fm.ascent + fm.descent) / 2f
            canvas.drawText(volLabel, bLeft + 12f * density, ty, textPaint)
        }
    }

    private fun drawGamerRgb(canvas: Canvas, now: Long): Boolean {
        val effect = prefs.rgbEffect
        val isFull = prefs.rgbZone == TabPadPrefs.RGB_ZONE_FULL
        val speed = rgbSpeedMultiplier()
        val bright = rgbBrightnessMultiplier()
        val pad = (if (isFull) 4f else 10f) * density
        val radius = 22f * density
        bezelRect.set(
            safeInsetLeft + pad + shiftX * 0.4f,
            safeInsetTop + pad + shiftY * 0.4f,
            width - safeInsetRight - pad + shiftX * 0.4f,
            height - safeInsetBottom - pad + shiftY * 0.4f
        )

        var keepAnimating = false

        when (effect) {
            TabPadPrefs.RGB_WAVE -> {
                if (isFull) {
                    val lin = rainbowLinearShader
                    if (lin != null) {
                        val shift = (now * 0.25f * speed) % (width * 2f).coerceAtLeast(1f)
                        shaderMatrix.setTranslate(shift, shift * 0.4f)
                        lin.setLocalMatrix(shaderMatrix)
                        rgbFillPaint.shader = lin
                        rgbFillPaint.alpha = (130 * bright).roundToInt().coerceIn(0, 255)
                        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), rgbFillPaint)
                    }
                }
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
                if (isFull) {
                    rgbFillPaint.shader = null
                    rgbFillPaint.color = c
                    rgbFillPaint.alpha = (115 * bright * pulse).roundToInt().coerceIn(0, 255)
                    canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), rgbFillPaint)
                }
                drawLayeredPerimeter(canvas, radius, null, c, bright * pulse)
                keepAnimating = true
            }
            TabPadPrefs.RGB_STATIC -> {
                val c = currentRgbBaseColor(now)
                if (isFull) {
                    rgbFillPaint.shader = null
                    rgbFillPaint.color = c
                    rgbFillPaint.alpha = (95 * bright).roundToInt().coerceIn(0, 255)
                    canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), rgbFillPaint)
                }
                drawLayeredPerimeter(canvas, radius, null, c, bright)
                if (prefs.rgbColorIndex == 6) keepAnimating = true
            }
            TabPadPrefs.RGB_REACTIVE -> {
                if (activeCount > 0) {
                    val c = currentRgbBaseColor(now)
                    if (isFull) {
                        rgbFillPaint.shader = null
                        rgbFillPaint.color = c
                        rgbFillPaint.alpha = (70 * bright).roundToInt().coerceIn(0, 255)
                        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), rgbFillPaint)
                    }
                    drawLayeredPerimeter(canvas, radius, null, c, bright * 0.7f)
                }
            }
        }

        // Expanding touch ripples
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
        // Top-center Exit Tutorial pill button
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

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked

        // Disable Android VSYNC touch buffering for minimum possible input latency
        if (action == MotionEvent.ACTION_DOWN) {
            requestUnbufferedDispatch(event)
        }

        // 1. Single-finger tap on Exit Tutorial button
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

        // 2. Single-finger tap inside top-right menu zone opens M3 Side Sheet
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

        // 3. Left-edge vertical volume slider gesture (single finger on left 46dp strip)
        if (prefs.volumeEdgeEnabled) {
            val leftStripMaxX = safeInsetLeft + 46f * density
            val topGuardY = safeInsetTop + 64f * density

            if (action == MotionEvent.ACTION_DOWN && event.pointerCount == 1 &&
                event.x <= leftStripMaxX && event.y >= topGuardY
            ) {
                volumeDragging = true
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
                    // 2nd finger landed: exit volume mode cleanly into normal multitouch
                    volumeDragging = false
                } else if (action == MotionEvent.ACTION_MOVE && event.pointerCount == 1) {
                    val dy = event.y - volumeLastY
                    volumeLastY = event.y
                    volumeThumbY = event.y
                    volumeAccumDy += dy
                    val stepPx = 22f * density
                    while (volumeAccumDy <= -stepPx) {
                        volumeAccumDy += stepPx
                        sendVolumeStep(up = true)
                    }
                    while (volumeAccumDy >= stepPx) {
                        volumeAccumDy -= stepPx
                        sendVolumeStep(up = false)
                    }
                    volumeHudUntil = SystemClock.uptimeMillis() + VOL_HUD_FADE_MS
                    invalidate()
                    return true
                } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    volumeDragging = false
                    volumeHudUntil = SystemClock.uptimeMillis() + VOL_HUD_FADE_MS
                    removeCallbacks(hideVolHudRunnable)
                    postDelayed(hideVolHudRunnable, VOL_HUD_FADE_MS + 40)
                    invalidate()
                    return true
                }
            }
        }

        // 4. Configurable haptic feedback for normal touchpad use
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

        val isGamer = prefs.themeMode == TabPadPrefs.THEME_GAMER
        if (isGamer && outCount > 0) {
            val now = SystemClock.uptimeMillis()
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
                val idx = event.actionIndex
                if (idx < event.pointerCount) {
                    spawnRipple(event.getX(idx), event.getY(idx), idx)
                }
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
