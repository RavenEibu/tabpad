package com.tabpad.app

import android.content.Context
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.HapticFeedbackConstants
import android.view.View

class HapticEngine(context: Context, private val prefs: TabPadPrefs) {

    private val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val mgr = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
        mgr?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }

    val hasVibrator: Boolean
        get() = vibrator?.hasVibrator() == true

    fun onSingleTouch(view: View) {
        if (!prefs.hapticsEnabled || !prefs.hapticOnTouch) return
        trigger(view, isGesture = false)
    }

    fun onMultitouchFingerAdded(view: View) {
        if (!prefs.hapticsEnabled || !prefs.hapticOnMultitouch) return
        trigger(view, isGesture = true)
    }

    fun preview(view: View) {
        trigger(view, isGesture = false, force = true)
    }

    private fun trigger(view: View, isGesture: Boolean, force: Boolean = false) {
        if (!force && !prefs.hapticsEnabled) return

        val (durationMs, amplitude) = when (prefs.hapticStrength) {
            0 -> if (isGesture) 12L to 65 else 8L to 45
            2 -> if (isGesture) 28L to 240 else 20L to 200
            else -> if (isGesture) 18L to 145 else 13L to 110
        }

        val vib = vibrator
        if (vib != null && vib.hasVibrator()) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    val amp = if (vib.hasAmplitudeControl()) amplitude else VibrationEffect.DEFAULT_AMPLITUDE
                    val effect = VibrationEffect.createOneShot(durationMs, amp)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        val attrs = VibrationAttributes.Builder()
                            .setUsage(VibrationAttributes.USAGE_TOUCH)
                            .build()
                        vib.vibrate(effect, attrs)
                    } else {
                        vib.vibrate(effect)
                    }
                    return
                } else {
                    @Suppress("DEPRECATION")
                    vib.vibrate(durationMs)
                    return
                }
            } catch (_: Exception) {
                // Fall back to view haptic feedback below
            }
        }

        val constant = if (isGesture) {
            HapticFeedbackConstants.LONG_PRESS
        } else {
            HapticFeedbackConstants.CLOCK_TICK
        }
        @Suppress("DEPRECATION")
        view.performHapticFeedback(constant, HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING)
    }
}
