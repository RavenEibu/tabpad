package com.tabpad.app

import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.color.DynamicColors
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.sidesheet.SideSheetDialog

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: TabPadPrefs
    private lateinit var haptics: HapticEngine
    private lateinit var transport: FrameTransport
    private lateinit var touchpadView: TouchpadView

    override fun onCreate(savedInstanceState: Bundle?) {
        prefs = TabPadPrefs(this)
        applyNightMode()
        if (prefs.themeMode == TabPadPrefs.THEME_SYSTEM) {
            DynamicColors.applyToActivityIfAvailable(this)
        }
        super.onCreate(savedInstanceState)

        haptics = HapticEngine(this, prefs)
        applyKeepScreenOn()

        transport = FrameTransport(port = 6969) { connected ->
            if (::touchpadView.isInitialized) {
                touchpadView.isConnected = connected
            }
        }

        touchpadView = TouchpadView(
            context = this,
            prefs = prefs,
            haptics = haptics,
            transport = transport,
            onMenuClick = { showSideSheetMenu() },
            onExitTutorial = {
                prefs.tutorialMode = false
                touchpadView.flashHud()
            }
        )
        setContentView(touchpadView)
        hideSystemBars()
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        transport.start()
    }

    override fun onPause() {
        transport.stop()
        super.onPause()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::touchpadView.isInitialized) {
            touchpadView.resolveThemeColors()
            hideSystemBars()
        }
    }

    private fun applyNightMode() {
        val target = if (prefs.themeMode == TabPadPrefs.THEME_SYSTEM) {
            AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        } else {
            AppCompatDelegate.MODE_NIGHT_YES
        }
        if (delegate.localNightMode != target) {
            delegate.localNightMode = target
        }
    }

    private fun applyKeepScreenOn() {
        if (prefs.keepScreenOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun themeHintFor(mode: Int): String = when (mode) {
        TabPadPrefs.THEME_OLED -> "Negro puro #000000 con auto-ocultado para evitar burn-in."
        TabPadPrefs.THEME_DARK -> "Superficie oscura con borde sutil y botón ··· visible."
        else -> "Sigue el tema claro/oscuro y Material You de la tablet."
    }

    private fun showSideSheetMenu() {
        val sheet = SideSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.side_sheet_menu, null)
        sheet.setContentView(view)

        val statusDot = view.findViewById<View>(R.id.statusDot)
        val tvStatus = view.findViewById<TextView>(R.id.tvConnectionStatus)
        val btnClose = view.findViewById<MaterialButton>(R.id.btnCloseSheet)
        val btnReconnect = view.findViewById<MaterialButton>(R.id.btnReconnect)
        val btnTutorial = view.findViewById<MaterialButton>(R.id.btnTutorialMode)

        val toggleTheme = view.findViewById<MaterialButtonToggleGroup>(R.id.toggleThemeMode)
        val tvThemeHint = view.findViewById<TextView>(R.id.tvThemeHint)
        val switchTouchFeedback = view.findViewById<MaterialSwitch>(R.id.switchTouchFeedback)
        val switchKeepScreenOn = view.findViewById<MaterialSwitch>(R.id.switchKeepScreenOn)

        val tvNoVib = view.findViewById<TextView>(R.id.tvNoVibratorNote)
        val switchHaptics = view.findViewById<MaterialSwitch>(R.id.switchHaptics)
        val toggleStrength = view.findViewById<MaterialButtonToggleGroup>(R.id.toggleHapticStrength)
        val switchHapticTouch = view.findViewById<MaterialSwitch>(R.id.switchHapticTouch)
        val switchHapticMultitouch = view.findViewById<MaterialSwitch>(R.id.switchHapticMultitouch)

        val connected = touchpadView.isConnected
        statusDot.setBackgroundColor(if (connected) Color.parseColor("#22C55E") else Color.parseColor("#F59E0B"))
        tvStatus.text = if (connected) "USB · Conectado" else "Esperando PC..."

        btnTutorial.text = if (prefs.tutorialMode) {
            "Salir del modo tutorial"
        } else {
            "Abrir modo tutorial de gestos"
        }

        if (!haptics.hasVibrator) {
            tvNoVib.visibility = View.VISIBLE
        }

        val initialThemeId = when (prefs.themeMode) {
            TabPadPrefs.THEME_DARK -> R.id.btnThemeDark
            TabPadPrefs.THEME_SYSTEM -> R.id.btnThemeSystem
            else -> R.id.btnThemeOled
        }
        toggleTheme.check(initialThemeId)
        tvThemeHint.text = themeHintFor(prefs.themeMode)
        switchTouchFeedback.isChecked = prefs.showTouchFeedback
        switchKeepScreenOn.isChecked = prefs.keepScreenOn

        fun updateHapticSubControls(enabled: Boolean) {
            toggleStrength.isEnabled = enabled
            for (i in 0 until toggleStrength.childCount) {
                toggleStrength.getChildAt(i).isEnabled = enabled
            }
            switchHapticTouch.isEnabled = enabled
            switchHapticMultitouch.isEnabled = enabled
        }

        switchHaptics.isChecked = prefs.hapticsEnabled
        val initialStrengthId = when (prefs.hapticStrength) {
            0 -> R.id.btnHapticLow
            2 -> R.id.btnHapticHigh
            else -> R.id.btnHapticMedium
        }
        toggleStrength.check(initialStrengthId)
        switchHapticTouch.isChecked = prefs.hapticOnTouch
        switchHapticMultitouch.isChecked = prefs.hapticOnMultitouch
        updateHapticSubControls(prefs.hapticsEnabled)

        btnClose.setOnClickListener { sheet.dismiss() }
        btnReconnect.setOnClickListener {
            transport.reconnect()
            touchpadView.flashHud()
            sheet.dismiss()
        }
        btnTutorial.setOnClickListener {
            prefs.tutorialMode = !prefs.tutorialMode
            touchpadView.flashHud()
            sheet.dismiss()
        }

        toggleTheme.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val newMode = when (checkedId) {
                R.id.btnThemeDark -> TabPadPrefs.THEME_DARK
                R.id.btnThemeSystem -> TabPadPrefs.THEME_SYSTEM
                else -> TabPadPrefs.THEME_OLED
            }
            if (newMode != prefs.themeMode) {
                prefs.themeMode = newMode
                tvThemeHint.text = themeHintFor(newMode)
                sheet.dismiss()
                recreate()
            }
        }

        switchTouchFeedback.setOnCheckedChangeListener { _, isChecked ->
            prefs.showTouchFeedback = isChecked
            touchpadView.invalidate()
        }

        switchKeepScreenOn.setOnCheckedChangeListener { _, isChecked ->
            prefs.keepScreenOn = isChecked
            applyKeepScreenOn()
        }

        switchHaptics.setOnCheckedChangeListener { _, isChecked ->
            prefs.hapticsEnabled = isChecked
            updateHapticSubControls(isChecked)
            if (isChecked) haptics.preview(view)
        }

        toggleStrength.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            prefs.hapticStrength = when (checkedId) {
                R.id.btnHapticLow -> 0
                R.id.btnHapticHigh -> 2
                else -> 1
            }
            if (prefs.hapticsEnabled) haptics.preview(view)
        }

        switchHapticTouch.setOnCheckedChangeListener { _, isChecked ->
            prefs.hapticOnTouch = isChecked
            if (isChecked && prefs.hapticsEnabled) haptics.preview(view)
        }

        switchHapticMultitouch.setOnCheckedChangeListener { _, isChecked ->
            prefs.hapticOnMultitouch = isChecked
            if (isChecked && prefs.hapticsEnabled) haptics.preview(view)
        }

        sheet.setOnDismissListener {
            hideSystemBars()
            touchpadView.flashHud()
        }
        sheet.show()
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowCompat.getInsetsController(window, touchpadView)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }
}
