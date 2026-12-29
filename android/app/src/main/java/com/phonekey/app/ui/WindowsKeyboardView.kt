package com.phonekey.app.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import androidx.core.graphics.ColorUtils
import com.phonekey.app.input.ModifierKey
import com.phonekey.app.input.ModifierVisualState
import com.phonekey.app.prefs.HapticStrength
import com.phonekey.app.prefs.KeyHeightOption
import com.phonekey.app.protocol.Protocol

enum class KeyCapKind {
    NORMAL,
    SPECIAL,
    ACCENT,
    NEOVIM
}

data class KeyboardKeySpec(
    val id: String,
    val primaryLabel: String,
    val secondaryLabel: String? = null,
    val canonicalKey: String? = null,
    val macroId: String? = null,
    val modifierKey: ModifierKey? = null,
    val weight: Float = 1f,
    val isLetter: Boolean = false,
    val alwaysHardwareHold: Boolean = false,
    val kind: KeyCapKind = KeyCapKind.NORMAL,
    val stackedBottom: KeyboardKeySpec? = null
)

/**
 * Full Portrait Windows Keyboard rendered as a multi-touch Canvas View calibrated for
 * Samsung Galaxy S23 (~360x780 dp). Supports:
 * - True multi-touch chords (e.g. holding Row-4 Shift while tapping letters, or fast 2-thumb rolling).
 * - Smart Long-Press mode (tap primary, hold for secondary shifted symbol shown top-right).
 * - Hardware Hold mode (raw physical `down` + typematic repeat + `up` on release).
 * - Navigation/editing keys (`Backspace`, `Space`, `Enter`, `Arrows`) ALWAYS use physical `down`/`up`.
 * - Crisp adaptive heights (Compact / Balanced / Tall) and Material 3 Studio theme palettes.
 */
class WindowsKeyboardView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    interface Listener {
        fun onKeyTap(canonicalKey: String, extraModifiers: List<String>, displayLabel: String)
        fun onKeyDown(canonicalKey: String, displayLabel: String)
        fun onKeyRepeatDown(canonicalKey: String)
        fun onKeyUp(canonicalKey: String)
        fun onMacroTap(macroId: String, displayLabel: String)
        fun onModifierPress(mod: ModifierKey, nowMs: Long)
        fun onModifierHoldThreshold(mod: ModifierKey)
        fun onModifierRelease(mod: ModifierKey, nowMs: Long)
    }

    private data class PlacedKey(
        val spec: KeyboardKeySpec,
        val rect: RectF,
        val rowIndex: Int
    )

    private data class PointerSession(
        val pointerId: Int,
        val placed: PlacedKey,
        var longPressFired: Boolean = false,
        var hardwareDownSent: Boolean = false,
        var pendingRunnable: Runnable? = null
    )

    var listener: Listener? = null
    var hapticStrength: HapticStrength = HapticStrength.CRISP
    var longPressDelayMs: Long = 320L

    private var palette: ThemePalette = ThemePalettes.AURORA
    private var keyHeightOption: KeyHeightOption = KeyHeightOption.BALANCED
    private var hardwareHoldMode: Boolean = false
    private var shiftActive: Boolean = false
    private var capsLockActive: Boolean = false
    private var shiftVisualState: ModifierVisualState = ModifierVisualState.IDLE

    private val density = resources.displayMetrics.density
    private val placedKeys = mutableListOf<PlacedKey>()
    private val activePointers = HashMap<Int, PointerSession>()

    private val keyFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val keyBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val primaryTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val secondaryTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.RIGHT
        typeface = Typeface.DEFAULT
    }
    private val popupFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val popupBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
    }
    private val popupTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textSize = 20f * density
    }
    private val lockDotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val popupRect = RectF()

    fun setThemePalette(newPalette: ThemePalette) {
        palette = newPalette
        invalidate()
    }

    fun setKeyHeightOption(option: KeyHeightOption) {
        if (keyHeightOption != option) {
            keyHeightOption = option
            requestLayout()
            invalidate()
        }
    }

    fun setHardwareHoldMode(enabled: Boolean) {
        if (hardwareHoldMode != enabled) {
            hardwareHoldMode = enabled
            invalidate()
        }
    }

    fun updateModifierAndLockVisuals(
        shiftVisual: ModifierVisualState,
        capsLock: Boolean
    ) {
        val nextShiftActive = shiftVisual != ModifierVisualState.IDLE
        if (shiftVisualState != shiftVisual || shiftActive != nextShiftActive || capsLockActive != capsLock) {
            shiftVisualState = shiftVisual
            shiftActive = nextShiftActive
            capsLockActive = capsLock
            invalidate()
        }
    }

    fun cancelAllActiveTouches() {
        val sessions = activePointers.values.toList()
        activePointers.clear()
        for (session in sessions) {
            session.pendingRunnable?.let { removeCallbacks(it) }
            val spec = session.placed.spec
            if (spec.modifierKey != null) {
                listener?.onModifierRelease(spec.modifierKey, SystemClock.uptimeMillis())
            } else if (session.hardwareDownSent && spec.canonicalKey != null) {
                listener?.onKeyUp(spec.canonicalKey)
            }
        }
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val rowGap = ROW_GAP_DP * density
        val vPad = VERTICAL_PAD_DP * density
        val stdRowH = keyHeightOption.standardRowDp * density
        val botRowH = keyHeightOption.bottomRowDp * density
        val totalHeight = (vPad * 2f + stdRowH * 4f + botRowH + rowGap * 4f).toInt()
        setMeasuredDimension(w, resolveSize(totalHeight, heightMeasureSpec))
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuildKeyGeometry(w.toFloat(), h.toFloat())
    }

    private fun rebuildKeyGeometry(totalW: Float, totalH: Float) {
        placedKeys.clear()
        if (totalW <= 0f || totalH <= 0f) return

        val hPad = HORIZONTAL_PAD_DP * density
        val vPad = VERTICAL_PAD_DP * density
        val keyGap = KEY_GAP_DP * density
        val rowGap = ROW_GAP_DP * density
        val usableW = (totalW - hPad * 2f).coerceAtLeast(1f)
        val usableH = (totalH - vPad * 2f - rowGap * 4f).coerceAtLeast(1f)

        val stdRatio = keyHeightOption.standardRowDp
        val botRatio = keyHeightOption.bottomRowDp
        val totalRatio = stdRatio * 4f + botRatio
        val stdRowH = usableH * (stdRatio / totalRatio)
        val botRowH = usableH * (botRatio / totalRatio)

        var y = vPad
        KEYBOARD_ROWS.forEachIndexed { rowIdx, rowSpecs ->
            val rowH = if (rowIdx == KEYBOARD_ROWS.lastIndex) botRowH else stdRowH
            val totalWeight = rowSpecs.sumOf { it.weight.toDouble() }.toFloat().coerceAtLeast(1f)
            val totalGapW = keyGap * (rowSpecs.size - 1)
            val availableRowW = (usableW - totalGapW).coerceAtLeast(1f)

            var x = hPad
            rowSpecs.forEach { spec ->
                val cellW = availableRowW * (spec.weight / totalWeight)
                val stacked = spec.stackedBottom
                if (stacked != null) {
                    val splitGap = 2.5f * density
                    val halfH = (rowH - splitGap) * 0.5f
                    placedKeys.add(PlacedKey(spec, RectF(x, y, x + cellW, y + halfH), rowIdx))
                    placedKeys.add(PlacedKey(stacked, RectF(x, y + halfH + splitGap, x + cellW, y + rowH), rowIdx))
                } else {
                    placedKeys.add(PlacedKey(spec, RectF(x, y, x + cellW, y + rowH), rowIdx))
                }
                x += cellW + keyGap
            }
            y += rowH + rowGap
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (placedKeys.isEmpty() && width > 0 && height > 0) {
            rebuildKeyGeometry(width.toFloat(), height.toFloat())
        }

        val cornerR = 8f * density
        val pressedIds = activePointers.values.associate { it.placed.spec.id to it }
        val uppercaseLetters = shiftActive xor capsLockActive

        // 1. Draw all key caps
        for (placed in placedKeys) {
            val spec = placed.spec
            val rect = placed.rect
            val session = pressedIds[spec.id]
            val isPressed = session != null

            val isShiftKey = spec.modifierKey == ModifierKey.SHIFT
            val shiftLocked = isShiftKey && shiftVisualState == ModifierVisualState.LOCKED
            val shiftArmed = isShiftKey && shiftVisualState == ModifierVisualState.ARMED
            val shiftHeld = isShiftKey && shiftVisualState == ModifierVisualState.HELD

            keyFillPaint.color = when {
                shiftLocked -> palette.accentPrimary
                isPressed || shiftHeld -> palette.keyCapPressedBg
                shiftArmed -> ColorUtils.setAlphaComponent(palette.accentPrimary, 42)
                spec.kind == KeyCapKind.NEOVIM -> palette.neovimBg
                spec.kind == KeyCapKind.ACCENT -> ColorUtils.setAlphaComponent(palette.accentPrimary, if (palette.isLight) 48 else 64)
                spec.kind == KeyCapKind.SPECIAL -> palette.keyCapSpecialBg
                else -> palette.keyCapBg
            }

            canvas.drawRoundRect(rect, cornerR, cornerR, keyFillPaint)

            keyBorderPaint.strokeWidth = if (shiftArmed || isPressed) 1.5f * density else 0.9f * density
            keyBorderPaint.color = when {
                shiftLocked || shiftArmed || isPressed -> palette.accentPrimary
                spec.kind == KeyCapKind.NEOVIM -> ColorUtils.setAlphaComponent(palette.neovimAccent, 130)
                spec.kind == KeyCapKind.ACCENT -> ColorUtils.setAlphaComponent(palette.accentPrimary, 145)
                else -> palette.keyCapBorder
            }
            canvas.drawRoundRect(rect, cornerR, cornerR, keyBorderPaint)

            // Subtle lock bar indicator on Shift when double-tap LOCKED
            if (shiftLocked) {
                lockDotPaint.color = palette.accentOnColor
                canvas.drawCircle(rect.right - 6f * density, rect.top + 6f * density, 2.5f * density, lockDotPaint)
            }

            // Secondary shifted hint in top-right corner
            val sec = spec.secondaryLabel
            if (sec != null && (!spec.isLetter || !hardwareHoldMode)) {
                val showProminentHint = !spec.isLetter && shiftActive
                secondaryTextPaint.textSize = (if (rect.height() < 34f * density) 8.5f else 9.5f) * density
                secondaryTextPaint.color = when {
                    showProminentHint -> palette.accentPrimary
                    hardwareHoldMode -> ColorUtils.setAlphaComponent(palette.textHint, 120)
                    else -> palette.textSecondary
                }
                val secY = rect.top + secondaryTextPaint.textSize + 2.5f * density
                canvas.drawText(sec, rect.right - 3.5f * density, secY, secondaryTextPaint)
            }

            // Primary key label
            val mainLabel = when {
                spec.isLetter && uppercaseLetters -> spec.primaryLabel.uppercase()
                spec.isLetter -> spec.primaryLabel.lowercase()
                else -> spec.primaryLabel
            }

            val baseTextSp = when {
                rect.height() < 32f * density -> 11.5f
                mainLabel.length >= 4 -> 11.5f
                mainLabel.length == 2 -> 12.5f
                spec.isLetter -> 15.5f
                else -> 14.5f
            }
            primaryTextPaint.textSize = baseTextSp * density
            primaryTextPaint.color = when {
                shiftLocked -> palette.accentOnColor
                shiftArmed -> palette.accentPrimary
                spec.kind == KeyCapKind.NEOVIM -> palette.neovimAccent
                spec.kind == KeyCapKind.ACCENT -> if (palette.isLight) palette.accentPrimary else palette.textPrimary
                else -> palette.textPrimary
            }

            val yShift = if (sec != null && rect.height() >= 36f * density) 3.5f * density else 0f
            val textY = rect.centerY() + yShift - (primaryTextPaint.descent() + primaryTextPaint.ascent()) * 0.5f
            canvas.drawText(mainLabel, rect.centerX(), textY, primaryTextPaint)
        }

        // 2. Draw crisp press preview badges for pressed character/symbol keys
        for (session in activePointers.values) {
            val spec = session.placed.spec
            if (spec.modifierKey != null || spec.alwaysHardwareHold || spec.macroId != null) continue
            val rect = session.placed.rect
            val label = if (session.longPressFired && spec.secondaryLabel != null) {
                spec.secondaryLabel
            } else if (spec.isLetter && uppercaseLetters) {
                spec.primaryLabel.uppercase()
            } else {
                spec.primaryLabel
            }

            val popW = (rect.width() * 1.38f).coerceAtLeast(36f * density)
            val popH = 40f * density
            val cx = rect.centerX().coerceIn(popW * 0.5f + 2f * density, width - popW * 0.5f - 2f * density)
            val popBottom = (rect.top - 4f * density).coerceAtLeast(popH + 2f * density)
            val popTop = (popBottom - popH).coerceAtLeast(2f * density)
            popupRect.set(cx - popW * 0.5f, popTop, cx + popW * 0.5f, popTop + popH)

            popupFillPaint.color = if (session.longPressFired) {
                palette.accentPrimary
            } else if (palette.isLight) {
                palette.bgTop
            } else {
                ColorUtils.blendARGB(palette.bgMid, palette.accentPrimary, 0.25f)
            }
            canvas.drawRoundRect(popupRect, 10f * density, 10f * density, popupFillPaint)

            popupBorderPaint.color = palette.accentPrimary
            canvas.drawRoundRect(popupRect, 10f * density, 10f * density, popupBorderPaint)

            popupTextPaint.color = if (session.longPressFired) palette.accentOnColor else palette.textPrimary
            val ty = popupRect.centerY() - (popupTextPaint.descent() + popupTextPaint.ascent()) * 0.5f
            canvas.drawText(label, popupRect.centerX(), ty, popupTextPaint)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val nowMs = SystemClock.uptimeMillis()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val idx = event.actionIndex
                val pid = event.getPointerId(idx)
                val hit = findKeyAt(event.getX(idx), event.getY(idx))
                if (hit != null) {
                    beginPointerSession(pid, hit, nowMs)
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val idx = event.actionIndex
                val pid = event.getPointerId(idx)
                endPointerSession(pid, nowMs, cancelled = false)
                if (activePointers.isEmpty()) {
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                val pids = activePointers.keys.toList()
                for (pid in pids) {
                    endPointerSession(pid, nowMs, cancelled = true)
                }
                parent?.requestDisallowInterceptTouchEvent(false)
                invalidate()
                return true
            }
        }
        return true
    }

    override fun onDetachedFromWindow() {
        cancelAllActiveTouches()
        super.onDetachedFromWindow()
    }

    private fun beginPointerSession(pointerId: Int, placed: PlacedKey, nowMs: Long) {
        val spec = placed.spec
        val session = PointerSession(pointerId, placed)
        activePointers[pointerId] = session
        HapticHelper.performKeyTap(this, hapticStrength)

        // 1. Modifier key (Row-4 Shift)
        if (spec.modifierKey != null) {
            listener?.onModifierPress(spec.modifierKey, nowMs)
            val holdRunnable = Runnable {
                if (activePointers[pointerId] === session) {
                    listener?.onModifierHoldThreshold(spec.modifierKey)
                    invalidate()
                }
            }
            session.pendingRunnable = holdRunnable
            postDelayed(holdRunnable, MODIFIER_HOLD_THRESHOLD_MS)
            return
        }

        // 2. Macro key (:w)
        if (spec.macroId != null) {
            return
        }

        val canonical = spec.canonicalKey ?: return

        // 3. Hardware Hold (always for nav/editing keys, or all keys when Hardware Hold toggle is ON)
        if (spec.alwaysHardwareHold || hardwareHoldMode) {
            session.hardwareDownSent = true
            listener?.onKeyDown(canonical, spec.primaryLabel)
            val repeatRunnable = object : Runnable {
                override fun run() {
                    if (activePointers[pointerId] === session && session.hardwareDownSent) {
                        listener?.onKeyRepeatDown(canonical)
                        postDelayed(this, REPEAT_INTERVAL_MS)
                    }
                }
            }
            session.pendingRunnable = repeatRunnable
            postDelayed(repeatRunnable, REPEAT_INITIAL_DELAY_MS)
            return
        }

        // 4. Smart Long-Press mode (default for character/symbol keys)
        if (spec.secondaryLabel != null) {
            val lpRunnable = Runnable {
                if (activePointers[pointerId] === session && !session.longPressFired) {
                    session.longPressFired = true
                    HapticHelper.performLongPress(this, hapticStrength)
                    listener?.onKeyTap(
                        canonicalKey = canonical,
                        extraModifiers = listOf(Protocol.Keys.SHIFT),
                        displayLabel = spec.secondaryLabel
                    )
                    invalidate()
                }
            }
            session.pendingRunnable = lpRunnable
            postDelayed(lpRunnable, longPressDelayMs)
        }
    }

    private fun endPointerSession(pointerId: Int, nowMs: Long, cancelled: Boolean) {
        val session = activePointers.remove(pointerId) ?: return
        session.pendingRunnable?.let { removeCallbacks(it) }
        session.pendingRunnable = null

        val spec = session.placed.spec

        if (spec.modifierKey != null) {
            listener?.onModifierRelease(spec.modifierKey, nowMs)
            return
        }

        if (spec.macroId != null) {
            if (!cancelled) {
                listener?.onMacroTap(spec.macroId, "${spec.primaryLabel} ↵")
            }
            return
        }

        val canonical = spec.canonicalKey ?: return
        if (session.hardwareDownSent) {
            listener?.onKeyUp(canonical)
            return
        }

        if (!cancelled && !session.longPressFired) {
            val label = if (spec.isLetter && (shiftActive xor capsLockActive)) {
                spec.primaryLabel.uppercase()
            } else {
                spec.primaryLabel
            }
            listener?.onKeyTap(canonical, emptyList(), label)
        }
    }

    private fun findKeyAt(x: Float, y: Float): PlacedKey? {
        // First exact hit test
        for (placed in placedKeys) {
            if (placed.rect.contains(x, y)) return placed
        }
        // Nearest key fallback for taps landing on the 2dp gap between keys
        var best: PlacedKey? = null
        var bestDistSq = Float.MAX_VALUE
        val maxSnapDist = 14f * density
        val maxSnapDistSq = maxSnapDist * maxSnapDist
        for (placed in placedKeys) {
            val cx = x.coerceIn(placed.rect.left, placed.rect.right)
            val cy = y.coerceIn(placed.rect.top, placed.rect.bottom)
            val dx = x - cx
            val dy = y - cy
            val distSq = dx * dx + dy * dy
            if (distSq < bestDistSq && distSq <= maxSnapDistSq) {
                bestDistSq = distSq
                best = placed
            }
        }
        return best
    }

    companion object {
        private const val HORIZONTAL_PAD_DP = 4f
        private const val VERTICAL_PAD_DP = 4f
        private const val KEY_GAP_DP = 2.5f
        private const val ROW_GAP_DP = 4.5f
        private const val MODIFIER_HOLD_THRESHOLD_MS = 180L
        private const val REPEAT_INITIAL_DELAY_MS = 340L
        private const val REPEAT_INTERVAL_MS = 55L

        private fun letter(ch: String) = KeyboardKeySpec(
            id = "key_$ch",
            primaryLabel = ch,
            secondaryLabel = ch.uppercase(),
            canonicalKey = ch,
            isLetter = true
        )

        private fun symbol(primary: String, secondary: String, canonical: String, weight: Float = 1f) = KeyboardKeySpec(
            id = "key_$canonical",
            primaryLabel = primary,
            secondaryLabel = secondary,
            canonicalKey = canonical,
            weight = weight
        )

        val KEYBOARD_ROWS: List<List<KeyboardKeySpec>> = listOf(
            // Row 1: 1-0, -, =
            listOf(
                symbol("1", "!", Protocol.Keys.DIGIT_1),
                symbol("2", "@", Protocol.Keys.DIGIT_2),
                symbol("3", "#", Protocol.Keys.DIGIT_3),
                symbol("4", "$", Protocol.Keys.DIGIT_4),
                symbol("5", "%", Protocol.Keys.DIGIT_5),
                symbol("6", "^", Protocol.Keys.DIGIT_6),
                symbol("7", "&", Protocol.Keys.DIGIT_7),
                symbol("8", "*", Protocol.Keys.DIGIT_8),
                symbol("9", "(", Protocol.Keys.DIGIT_9),
                symbol("0", ")", Protocol.Keys.DIGIT_0),
                symbol("-", "_", Protocol.Keys.MINUS),
                symbol("=", "+", Protocol.Keys.EQUAL)
            ),
            // Row 2: Q-P, [, ]
            listOf(
                letter(Protocol.Keys.Q),
                letter(Protocol.Keys.W),
                letter(Protocol.Keys.E),
                letter(Protocol.Keys.R),
                letter(Protocol.Keys.T),
                letter(Protocol.Keys.Y),
                letter(Protocol.Keys.U),
                letter(Protocol.Keys.I),
                letter(Protocol.Keys.O),
                letter(Protocol.Keys.P),
                symbol("[", "{", Protocol.Keys.LBRACKET),
                symbol("]", "}", Protocol.Keys.RBRACKET)
            ),
            // Row 3: A-L, ;, '
            listOf(
                letter(Protocol.Keys.A),
                letter(Protocol.Keys.S),
                letter(Protocol.Keys.D),
                letter(Protocol.Keys.F),
                letter(Protocol.Keys.G),
                letter(Protocol.Keys.H),
                letter(Protocol.Keys.J),
                letter(Protocol.Keys.K),
                letter(Protocol.Keys.L),
                symbol(";", ":", Protocol.Keys.SEMICOLON),
                symbol("'", "\"", Protocol.Keys.APOSTROPHE)
            ),
            // Row 4: Shift, Z-M, ,, ., /, Backspace
            listOf(
                KeyboardKeySpec(
                    id = "key_shift",
                    primaryLabel = "⇧",
                    canonicalKey = Protocol.Keys.SHIFT,
                    modifierKey = ModifierKey.SHIFT,
                    weight = 1.30f,
                    kind = KeyCapKind.SPECIAL
                ),
                letter(Protocol.Keys.Z),
                letter(Protocol.Keys.X),
                letter(Protocol.Keys.C),
                letter(Protocol.Keys.V),
                letter(Protocol.Keys.B),
                letter(Protocol.Keys.N),
                letter(Protocol.Keys.M),
                symbol(",", "<", Protocol.Keys.COMMA),
                symbol(".", ">", Protocol.Keys.PERIOD),
                symbol("/", "?", Protocol.Keys.SLASH),
                KeyboardKeySpec(
                    id = "key_backspace",
                    primaryLabel = "⌫",
                    canonicalKey = Protocol.Keys.BACKSPACE,
                    weight = 1.35f,
                    alwaysHardwareHold = true,
                    kind = KeyCapKind.SPECIAL
                )
            ),
            // Row 5: `, \, :w, Space, Enter, Inverted-T Arrow Cluster
            listOf(
                symbol("`", "~", Protocol.Keys.GRAVE, weight = 0.85f),
                symbol("\\", "|", Protocol.Keys.BACKSLASH, weight = 0.85f),
                KeyboardKeySpec(
                    id = "macro_neovim_save",
                    primaryLabel = ":w",
                    macroId = Protocol.Macros.NEOVIM_SAVE,
                    weight = 1.0f,
                    kind = KeyCapKind.NEOVIM
                ),
                KeyboardKeySpec(
                    id = "key_space",
                    primaryLabel = "Space",
                    canonicalKey = Protocol.Keys.SPACE,
                    weight = 2.95f,
                    alwaysHardwareHold = true,
                    kind = KeyCapKind.NORMAL
                ),
                KeyboardKeySpec(
                    id = "key_enter",
                    primaryLabel = "↵",
                    canonicalKey = Protocol.Keys.ENTER,
                    weight = 1.30f,
                    alwaysHardwareHold = true,
                    kind = KeyCapKind.ACCENT
                ),
                KeyboardKeySpec(
                    id = "key_left",
                    primaryLabel = "◀",
                    canonicalKey = Protocol.Keys.LEFT,
                    weight = 0.95f,
                    alwaysHardwareHold = true,
                    kind = KeyCapKind.SPECIAL
                ),
                KeyboardKeySpec(
                    id = "key_up",
                    primaryLabel = "▲",
                    canonicalKey = Protocol.Keys.UP,
                    weight = 1.05f,
                    alwaysHardwareHold = true,
                    kind = KeyCapKind.SPECIAL,
                    stackedBottom = KeyboardKeySpec(
                        id = "key_down",
                        primaryLabel = "▼",
                        canonicalKey = Protocol.Keys.DOWN,
                        weight = 1.05f,
                        alwaysHardwareHold = true,
                        kind = KeyCapKind.SPECIAL
                    )
                ),
                KeyboardKeySpec(
                    id = "key_right",
                    primaryLabel = "▶",
                    canonicalKey = Protocol.Keys.RIGHT,
                    weight = 0.95f,
                    alwaysHardwareHold = true,
                    kind = KeyCapKind.SPECIAL
                )
            )
        )

        /** Flattened list of every key spec (including stacked arrows) for validation tests. */
        fun allSpecs(): List<KeyboardKeySpec> = buildList {
            for (row in KEYBOARD_ROWS) {
                for (spec in row) {
                    add(spec)
                    spec.stackedBottom?.let { add(it) }
                }
            }
        }
    }
}
