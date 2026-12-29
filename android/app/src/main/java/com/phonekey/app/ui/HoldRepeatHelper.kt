package com.phonekey.app.ui

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import com.phonekey.app.prefs.HapticStrength

/**
 * Attaches smooth press-and-hold auto-repeat or true physical key down/up behavior
 * to companion editing & navigation buttons.
 */
object HoldRepeatHelper {

    private val handler = Handler(Looper.getMainLooper())
    private const val INITIAL_DELAY_MS = 320L
    private const val REPEAT_INTERVAL_MS = 55L
    private const val MACRO_REPEAT_INTERVAL_MS = 115L

    /**
     * True hardware `down` on touch, repeated `down` for Windows typematic repeat,
     * and guaranteed `up` on release/cancel.
     */
    @SuppressLint("ClickableViewAccessibility")
    fun attachPhysicalHold(
        view: View,
        hapticProvider: () -> HapticStrength,
        onDown: () -> Unit,
        onRepeatDown: () -> Unit,
        onUp: () -> Unit
    ) {
        var active = false
        val repeatTask = object : Runnable {
            override fun run() {
                if (active) {
                    onRepeatDown()
                    handler.postDelayed(this, REPEAT_INTERVAL_MS)
                }
            }
        }
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    active = true
                    HapticHelper.performKeyTap(v, hapticProvider())
                    onDown()
                    handler.removeCallbacks(repeatTask)
                    handler.postDelayed(repeatTask, INITIAL_DELAY_MS)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    if (active) {
                        active = false
                        handler.removeCallbacks(repeatTask)
                        onUp()
                    }
                    true
                }
                else -> false
            }
        }
    }

    /**
     * Fires immediately on press and repeats smoothly while held (ideal for
     * `word_backspace`, `word_delete`, `word_left`, `word_right`).
     */
    @SuppressLint("ClickableViewAccessibility")
    fun attachMacroHoldRepeat(
        view: View,
        hapticProvider: () -> HapticStrength,
        onTrigger: () -> Unit
    ) {
        var active = false
        val repeatTask = object : Runnable {
            override fun run() {
                if (active) {
                    HapticHelper.performScrubTick(view, hapticProvider())
                    onTrigger()
                    handler.postDelayed(this, MACRO_REPEAT_INTERVAL_MS)
                }
            }
        }
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.isPressed = true
                    active = true
                    HapticHelper.performKeyTap(v, hapticProvider())
                    onTrigger()
                    handler.removeCallbacks(repeatTask)
                    handler.postDelayed(repeatTask, INITIAL_DELAY_MS)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.isPressed = false
                    active = false
                    handler.removeCallbacks(repeatTask)
                    true
                }
                else -> false
            }
        }
    }
}
