package com.tabpad.app

import android.content.Context

class TabPadPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("tabpad_prefs", Context.MODE_PRIVATE)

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

    var strictOledMode: Boolean
        get() = prefs.getBoolean("strict_oled", true)
        set(v) = prefs.edit().putBoolean("strict_oled", v).apply()

    var showTouchFeedback: Boolean
        get() = prefs.getBoolean("touch_feedback", false)
        set(v) = prefs.edit().putBoolean("touch_feedback", v).apply()

    var keepScreenOn: Boolean
        get() = prefs.getBoolean("keep_screen_on", true)
        set(v) = prefs.edit().putBoolean("keep_screen_on", v).apply()
}
