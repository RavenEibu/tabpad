package com.tabpad.app

import android.content.Context

class TabPadPrefs(context: Context) {
    companion object {
        const val CONN_BLUETOOTH = 0
        const val CONN_USB = 1
        const val CONN_WIFI = 2

        const val THEME_OLED = 0
        const val THEME_DARK = 1
        const val THEME_SYSTEM = 2
        const val THEME_GAMER = 3

        const val RGB_WAVE = 0
        const val RGB_BREATHING = 1
        const val RGB_REACTIVE = 2
        const val RGB_STATIC = 3

        const val VOL_SIDE_LEFT = 0
        const val VOL_SIDE_RIGHT = 1

        val RGB_PALETTE = intArrayOf(
            0xFF00F0FF.toInt(), // Cyan
            0xFFA855F7.toInt(), // Purple
            0xFFFF2A4B.toInt(), // Keychron Red
            0xFF00FF66.toInt(), // Neon Green
            0xFFFF6B00.toInt(), // Orange
            0xFFE2E8F0.toInt()  // Ice White
        )
    }

    private val prefs = context.getSharedPreferences("tabpad_prefs", Context.MODE_PRIVATE)

    var connectionMode: Int
        get() = prefs.getInt("connection_mode", CONN_WIFI).coerceIn(0, 2)
        set(v) = prefs.edit().putInt("connection_mode", v.coerceIn(0, 2)).apply()

    var lastWifiHost: String?
        get() = prefs.getString("last_wifi_host", null)
        set(v) = prefs.edit().putString("last_wifi_host", v).apply()

    var lastBtAddress: String?
        get() = prefs.getString("last_bt_address", null)
        set(v) = prefs.edit().putString("last_bt_address", v).apply()

    var themeMode: Int
        get() = prefs.getInt("theme_mode", THEME_OLED).coerceIn(0, 3)
        set(v) = prefs.edit().putInt("theme_mode", v.coerceIn(0, 3)).apply()

    var rgbEffect: Int
        get() = prefs.getInt("rgb_effect", RGB_WAVE).coerceIn(0, 3)
        set(v) = prefs.edit().putInt("rgb_effect", v.coerceIn(0, 3)).apply()

    var rgbColorIndex: Int
        get() = prefs.getInt("rgb_color_idx", 0).coerceIn(0, 6)
        set(v) = prefs.edit().putInt("rgb_color_idx", v.coerceIn(0, 6)).apply()

    var rgbSpeed: Int
        get() = prefs.getInt("rgb_speed", 1).coerceIn(0, 2)
        set(v) = prefs.edit().putInt("rgb_speed", v.coerceIn(0, 2)).apply()

    var rgbBrightness: Int
        get() = prefs.getInt("rgb_brightness", 1).coerceIn(0, 2)
        set(v) = prefs.edit().putInt("rgb_brightness", v.coerceIn(0, 2)).apply()

    var rgbSyncOpenRgb: Boolean
        get() = prefs.getBoolean("rgb_sync_openrgb", false)
        set(v) = prefs.edit().putBoolean("rgb_sync_openrgb", v).apply()

    var palmRejectionEnabled: Boolean
        get() = prefs.getBoolean("palm_rejection", true)
        set(v) = prefs.edit().putBoolean("palm_rejection", v).apply()

    var palmSensitivity: Int
        get() = prefs.getInt("palm_sensitivity", 1).coerceIn(0, 2)
        set(v) = prefs.edit().putInt("palm_sensitivity", v.coerceIn(0, 2)).apply()

    var bottomDeadZone: Int
        get() = prefs.getInt("bottom_deadzone", 0).coerceIn(0, 2)
        set(v) = prefs.edit().putInt("bottom_deadzone", v.coerceIn(0, 2)).apply()

    var pixelShiftEnabled: Boolean
        get() = prefs.getBoolean("pixel_shift", true)
        set(v) = prefs.edit().putBoolean("pixel_shift", v).apply()

    var volumeEdgeEnabled: Boolean
        get() = prefs.getBoolean("volume_edge", true)
        set(v) = prefs.edit().putBoolean("volume_edge", v).apply()

    var volumeEdgeSide: Int
        get() = prefs.getInt("volume_edge_side", VOL_SIDE_LEFT).coerceIn(0, 1)
        set(v) = prefs.edit().putInt("volume_edge_side", v.coerceIn(0, 1)).apply()

    var tutorialMode: Boolean
        get() = prefs.getBoolean("tutorial_mode", false)
        set(v) = prefs.edit().putBoolean("tutorial_mode", v).apply()

    var hapticsEnabled: Boolean
        get() = prefs.getBoolean("haptics_enabled", true)
        set(v) = prefs.edit().putBoolean("haptics_enabled", v).apply()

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
