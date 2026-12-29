package com.phonekey.app.ui

import android.view.HapticFeedbackConstants
import android.view.View
import com.phonekey.app.prefs.HapticStrength

object HapticHelper {

    fun performKeyTap(view: View, strength: HapticStrength) {
        when (strength) {
            HapticStrength.OFF -> Unit
            HapticStrength.SUBTLE -> view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            HapticStrength.CRISP -> view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }
    }

    fun performLongPress(view: View, strength: HapticStrength) {
        when (strength) {
            HapticStrength.OFF -> Unit
            HapticStrength.SUBTLE -> view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            HapticStrength.CRISP -> view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        }
    }

    fun performScrubTick(view: View, strength: HapticStrength) {
        when (strength) {
            HapticStrength.OFF -> Unit
            HapticStrength.SUBTLE, HapticStrength.CRISP ->
                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
    }
}
