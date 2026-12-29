package com.phonekey.app.input

import com.phonekey.app.protocol.Protocol

enum class ModifierKey(val canonicalId: String, val shortLabel: String) {
    CTRL(Protocol.Keys.CTRL, "CTRL"),
    SHIFT(Protocol.Keys.SHIFT, "SHIFT"),
    ALT(Protocol.Keys.ALT, "ALT"),
    WIN(Protocol.Keys.WIN, "WIN")
}

enum class ModifierVisualState {
    IDLE,
    ARMED,
    LOCKED,
    HELD
}

sealed class ModifierAction {
    data class SendKeyDown(val key: String) : ModifierAction()
    data class SendKeyUp(val key: String) : ModifierAction()
    data class SendKeyTap(val key: String, val modifiers: List<String>) : ModifierAction()
    data object SendReleaseAll : ModifierAction()
}

/**
 * Deterministic 3-state modifier state machine powering the Portrait Windows Keyboard:
 * 1. Single tap -> ARMED (one-shot): applies to the next non-modifier key tap (supports multi-mod stacking),
 *    then auto-disarms. Does NOT prematurely press/release physical Win/Alt on single tap so Windows Start Menu
 *    or menu bars never pop open unintentionally.
 * 2. Double-tap (within [doubleTapWindowMs], default 350ms) -> LOCKED: immediately sends real `KEY_EVENT down`
 *    and holds across multiple taps (e.g. lock Alt, tap Tab repeatedly, tap Alt again -> sends `up`).
 * 3. Touch-and-hold (multi-touch chord): sends real `down` once hold threshold fires OR immediately when another
 *    key is tapped while the modifier finger is still down, and sends `up` when the finger lifts.
 */
class ModifierStateMachine(
    private val doubleTapWindowMs: Long = DEFAULT_DOUBLE_TAP_WINDOW_MS
) {
    private val armed = LinkedHashSet<ModifierKey>()
    private val locked = LinkedHashSet<ModifierKey>()
    private val physicallyDown = LinkedHashSet<ModifierKey>()
    private val wireHeld = LinkedHashSet<ModifierKey>()
    private val usedInChordWhilePressed = HashSet<ModifierKey>()
    private val lastArmTapReleaseMs = HashMap<ModifierKey, Long>()
    private val armedAtPress = HashMap<ModifierKey, Boolean>()
    private val lockedAtPress = HashMap<ModifierKey, Boolean>()

    // Tracks one-shot armed modifiers that were pressed down temporarily for a held non-modifier key.
    private val heldNonModTempMods = HashMap<String, List<ModifierKey>>()
    private val heldNonModKeys = LinkedHashSet<String>()

    fun visualState(mod: ModifierKey): ModifierVisualState {
        return when {
            mod in locked -> ModifierVisualState.LOCKED
            mod in physicallyDown -> ModifierVisualState.HELD
            mod in armed -> ModifierVisualState.ARMED
            else -> ModifierVisualState.IDLE
        }
    }

    fun isShiftEffectivelyActive(): Boolean {
        return visualState(ModifierKey.SHIFT) != ModifierVisualState.IDLE
    }

    fun activeModifiers(): List<Pair<ModifierKey, ModifierVisualState>> {
        return ModifierKey.entries.mapNotNull { mod ->
            val st = visualState(mod)
            if (st != ModifierVisualState.IDLE) mod to st else null
        }
    }

    fun hasAnyWireHeldKey(): Boolean {
        return wireHeld.isNotEmpty() || heldNonModKeys.isNotEmpty()
    }

    fun onModifierPress(mod: ModifierKey, nowMs: Long): List<ModifierAction> {
        if (mod in physicallyDown) return emptyList()
        armedAtPress[mod] = mod in armed
        lockedAtPress[mod] = mod in locked
        physicallyDown.add(mod)
        usedInChordWhilePressed.remove(mod)
        return emptyList()
    }

    /**
     * Invoked by UI timer when a modifier key stays physically pressed past the
     * hold threshold (~180 ms), promoting it into a real hardware-held modifier.
     */
    fun onModifierHoldThreshold(mod: ModifierKey): List<ModifierAction> {
        if (mod !in physicallyDown) return emptyList()
        if (mod in wireHeld) return emptyList()
        armed.remove(mod)
        lastArmTapReleaseMs.remove(mod)
        wireHeld.add(mod)
        return listOf(ModifierAction.SendKeyDown(mod.canonicalId))
    }

    fun onModifierRelease(mod: ModifierKey, nowMs: Long): List<ModifierAction> {
        if (mod !in physicallyDown) return emptyList()
        physicallyDown.remove(mod)

        val wasLocked = lockedAtPress.remove(mod) == true
        val wasArmed = armedAtPress.remove(mod) == true
        val usedAsChord = usedInChordWhilePressed.remove(mod)

        // Case 1: Finger held it as a physical chord (via hold threshold or multi-touch key tap)
        if (!wasLocked && (usedAsChord || mod in wireHeld)) {
            if (wireHeld.remove(mod)) {
                return listOf(ModifierAction.SendKeyUp(mod.canonicalId))
            }
            return emptyList()
        }

        // Case 2: Tapped while LOCKED -> unlock and release on wire
        if (wasLocked) {
            locked.remove(mod)
            return if (wireHeld.remove(mod)) {
                listOf(ModifierAction.SendKeyUp(mod.canonicalId))
            } else {
                emptyList()
            }
        }

        // Case 3: Tapped while ARMED -> double-tap within window promotes to LOCKED; slow tap disarms
        if (wasArmed) {
            val prevArmMs = lastArmTapReleaseMs[mod]
            armed.remove(mod)
            lastArmTapReleaseMs.remove(mod)
            if (prevArmMs != null && (nowMs - prevArmMs) in 0L..doubleTapWindowMs) {
                locked.add(mod)
                return if (wireHeld.add(mod)) {
                    listOf(ModifierAction.SendKeyDown(mod.canonicalId))
                } else {
                    emptyList()
                }
            }
            return emptyList()
        }

        // Case 4: Tapped while IDLE -> ARM one-shot
        armed.add(mod)
        lastArmTapReleaseMs[mod] = nowMs
        return emptyList()
    }

    /**
     * Handles a non-modifier key tap (e.g., letter, symbol, macro-like key).
     * [extraModifiers] can supply implicit modifiers such as `listOf("shift")`
     * for smart long-press shifted symbols.
     */
    fun onNonModifierKeyTap(
        key: String,
        extraModifiers: List<String> = emptyList()
    ): List<ModifierAction> {
        val actions = mutableListOf<ModifierAction>()

        // Promote any currently finger-held modifiers immediately so multi-touch chords work
        // even faster than the hold threshold timer.
        for (mod in physicallyDown) {
            usedInChordWhilePressed.add(mod)
            armed.remove(mod)
            lastArmTapReleaseMs.remove(mod)
            if (mod !in wireHeld) {
                wireHeld.add(mod)
                actions.add(ModifierAction.SendKeyDown(mod.canonicalId))
            }
        }

        val wireHeldIds = wireHeld.map { it.canonicalId }.toSet()
        val tapModifiers = LinkedHashSet<String>()
        for (mod in armed) {
            if (mod.canonicalId !in wireHeldIds) {
                tapModifiers.add(mod.canonicalId)
            }
        }
        for (extra in extraModifiers) {
            if (extra !in wireHeldIds) {
                tapModifiers.add(extra)
            }
        }

        // Auto-disarm one-shot armed modifiers after consuming them.
        armed.clear()
        lastArmTapReleaseMs.clear()

        actions.add(ModifierAction.SendKeyTap(key, tapModifiers.toList()))
        return actions
    }

    /**
     * Handles physical `down` for hardware-hold keys (arrows, backspace, space,
     * or letters in Hardware Hold mode). Consumes any armed one-shot modifiers
     * for the duration of the press and releases them cleanly on [onNonModifierKeyUp].
     */
    fun onNonModifierKeyDown(key: String): List<ModifierAction> {
        val actions = mutableListOf<ModifierAction>()

        if (key in heldNonModKeys) {
            // Repeated typematic down for an already-held key.
            actions.add(ModifierAction.SendKeyDown(key))
            return actions
        }

        for (mod in physicallyDown) {
            usedInChordWhilePressed.add(mod)
            armed.remove(mod)
            lastArmTapReleaseMs.remove(mod)
            if (mod !in wireHeld) {
                wireHeld.add(mod)
                actions.add(ModifierAction.SendKeyDown(mod.canonicalId))
            }
        }

        val tempMods = mutableListOf<ModifierKey>()
        if (armed.isNotEmpty()) {
            for (mod in armed.toList()) {
                if (mod !in wireHeld) {
                    wireHeld.add(mod)
                    tempMods.add(mod)
                    actions.add(ModifierAction.SendKeyDown(mod.canonicalId))
                }
            }
            armed.clear()
            lastArmTapReleaseMs.clear()
        }
        if (tempMods.isNotEmpty()) {
            heldNonModTempMods[key] = tempMods
        }

        heldNonModKeys.add(key)
        actions.add(ModifierAction.SendKeyDown(key))
        return actions
    }

    fun onNonModifierKeyUp(key: String): List<ModifierAction> {
        val actions = mutableListOf<ModifierAction>()
        if (heldNonModKeys.remove(key)) {
            actions.add(ModifierAction.SendKeyUp(key))
        }
        val tempMods = heldNonModTempMods.remove(key)
        if (tempMods != null) {
            for (mod in tempMods.asReversed()) {
                if (mod !in locked && mod !in physicallyDown && wireHeld.remove(mod)) {
                    actions.add(ModifierAction.SendKeyUp(mod.canonicalId))
                }
            }
        }
        return actions
    }

    /**
     * Resets all local modifier/held states and emits [ModifierAction.SendReleaseAll]
     * so no key can ever remain stuck on Windows.
     */
    fun releaseAll(): List<ModifierAction> {
        armed.clear()
        locked.clear()
        physicallyDown.clear()
        wireHeld.clear()
        usedInChordWhilePressed.clear()
        lastArmTapReleaseMs.clear()
        armedAtPress.clear()
        lockedAtPress.clear()
        heldNonModTempMods.clear()
        heldNonModKeys.clear()
        return listOf(ModifierAction.SendReleaseAll)
    }

    companion object {
        const val DEFAULT_DOUBLE_TAP_WINDOW_MS = 350L
    }
}
