package com.tabpad.app

import android.content.Context

class TabPadPrefs(context: Context) {
    companion object {
        const val THEME_OLED = 0
        const val THEME_DARK = 1
        const val THEME_SYSTEM = 2
    }

    private val prefs = context.getSharedPreferences("tabpad_prefs", Context.MODE_PRIVATE)

    // 0 = OLED (#000000 + auto-hide), 1 = No OLED (dark bezel), 2 = System (light/dark + Dynamic Color)
    var themeMode: Int
        get() = prefs.getInt("theme_mode", THEME_OLED).coerceIn(0, 2)
        set(v) = prefs.edit().putInt("theme_mode", v.coerceIn(0, 2)).apply()

    var tutorialMode: Boolean
        get() = prefs.getBoolean("tutorial_mode", false)
        set(v) = prefs.edit().putBoolean("tutorial_mode", v).apply()

    var hapticsEnabled: Boolean
        get() = prefs.getBoolean("haptics_enabled", true)
        set(v) = prefs.edit().putBoolean("haptics_enabled", v).apply()

    // 0 = LOW, 1 = MEDIUM, 2 = HIGH
    var hapticStrength: Int
        get() = prefs.getInt("haptic_strength", 1).coerceIn(0, 2)
        set(v) = prefs.edit().putInt("haptic_strength", v.coerceIn(0, 2)).apply()

    var hapticOnTouch: Boolean
        get() = prefs.getBoolean("haptic_on_touch", true)
        set(v) = prefs.edit().putBoolean("haptic_on_touch", v).apply()

    var hapticOnMultitouch: Boolean
        get() = prefs.getBoolean("haptic_on_multitouch", true)
        set(v) = prefs.edit().putBoolean("haptic_on_multitouch", v).apply()

    var showTouchFeedback: Boolean
        get() = prefs.getBoolean("touch_feedback", false)
        set(v) = prefs.edit().putBoolean("touch_feedback", v).apply()

    var keepScreenOn: Boolean
        get() = prefs.getBoolean("keep_screen_on", true)
        set(v) = prefs.edit().putBoolean("keep_screen_on", v).apply()
}
