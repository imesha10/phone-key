package com.phonekey.app

import com.phonekey.app.input.ModifierAction
import com.phonekey.app.input.ModifierKey
import com.phonekey.app.input.ModifierStateMachine
import com.phonekey.app.input.ModifierVisualState
import com.phonekey.app.protocol.Protocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModifierStateMachineTest {

    @Test
    fun singleTapArmsOneShotAndAutoDisarmsAfterMultiModStack() {
        val sm = ModifierStateMachine()

        // Single tap Ctrl -> ARMED with NO premature down/up wire traffic
        assertEquals(emptyList<ModifierAction>(), sm.onModifierPress(ModifierKey.CTRL, 100L))
        assertEquals(ModifierVisualState.HELD, sm.visualState(ModifierKey.CTRL))
        assertEquals(emptyList<ModifierAction>(), sm.onModifierRelease(ModifierKey.CTRL, 150L))
        assertEquals(ModifierVisualState.ARMED, sm.visualState(ModifierKey.CTRL))

        // Stack Shift on top of Ctrl
        assertEquals(emptyList<ModifierAction>(), sm.onModifierPress(ModifierKey.SHIFT, 200L))
        assertEquals(emptyList<ModifierAction>(), sm.onModifierRelease(ModifierKey.SHIFT, 250L))
        assertEquals(ModifierVisualState.ARMED, sm.visualState(ModifierKey.SHIFT))
        assertTrue(sm.isShiftEffectivelyActive())

        // Tap P -> sends tap(p, ["ctrl", "shift"]) and auto-disarms both
        val tapActions = sm.onNonModifierKeyTap(Protocol.Keys.P)
        assertEquals(
            listOf(ModifierAction.SendKeyTap("p", listOf("ctrl", "shift"))),
            tapActions
        )
        assertEquals(ModifierVisualState.IDLE, sm.visualState(ModifierKey.CTRL))
        assertEquals(ModifierVisualState.IDLE, sm.visualState(ModifierKey.SHIFT))
        assertFalse(sm.isShiftEffectivelyActive())
    }

    @Test
    fun slowSecondTapCancelsArmedModifier() {
        val sm = ModifierStateMachine(doubleTapWindowMs = 350L)

        sm.onModifierPress(ModifierKey.WIN, 100L)
        sm.onModifierRelease(ModifierKey.WIN, 150L)
        assertEquals(ModifierVisualState.ARMED, sm.visualState(ModifierKey.WIN))

        // Second tap after 350ms cancels back to IDLE without emitting Win key events
        assertEquals(emptyList<ModifierAction>(), sm.onModifierPress(ModifierKey.WIN, 600L))
        assertEquals(emptyList<ModifierAction>(), sm.onModifierRelease(ModifierKey.WIN, 650L))
        assertEquals(ModifierVisualState.IDLE, sm.visualState(ModifierKey.WIN))
    }

    @Test
    fun doubleTapLocksWithRealDownHoldsAcrossMultipleTapsAndUnlocksWithUp() {
        val sm = ModifierStateMachine(doubleTapWindowMs = 350L)

        // Tap 1 -> ARMED
        sm.onModifierPress(ModifierKey.ALT, 100L)
        assertEquals(emptyList<ModifierAction>(), sm.onModifierRelease(ModifierKey.ALT, 140L))
        assertEquals(ModifierVisualState.ARMED, sm.visualState(ModifierKey.ALT))

        // Tap 2 within 350ms -> LOCKED + immediate SendKeyDown("alt")
        sm.onModifierPress(ModifierKey.ALT, 240L)
        assertEquals(
            listOf(ModifierAction.SendKeyDown("alt")),
            sm.onModifierRelease(ModifierKey.ALT, 290L)
        )
        assertEquals(ModifierVisualState.LOCKED, sm.visualState(ModifierKey.ALT))
        assertTrue(sm.hasAnyWireHeldKey())

        // Repeated Tab taps keep Alt physically held on PC
        assertEquals(
            listOf(ModifierAction.SendKeyTap("tab", emptyList())),
            sm.onNonModifierKeyTap(Protocol.Keys.TAB)
        )
        assertEquals(
            listOf(ModifierAction.SendKeyTap("tab", emptyList())),
            sm.onNonModifierKeyTap(Protocol.Keys.TAB)
        )
        assertEquals(ModifierVisualState.LOCKED, sm.visualState(ModifierKey.ALT))

        // Tap Alt again -> unlock + SendKeyUp("alt")
        sm.onModifierPress(ModifierKey.ALT, 900L)
        assertEquals(
            listOf(ModifierAction.SendKeyUp("alt")),
            sm.onModifierRelease(ModifierKey.ALT, 950L)
        )
        assertEquals(ModifierVisualState.IDLE, sm.visualState(ModifierKey.ALT))
        assertFalse(sm.hasAnyWireHeldKey())
    }

    @Test
    fun touchAndHoldMultiTouchChordSendsDownAndUpCleanly() {
        val sm = ModifierStateMachine()

        // Path A: Fast multi-touch chord before hold threshold fires
        sm.onModifierPress(ModifierKey.CTRL, 100L)
        assertEquals(
            listOf(
                ModifierAction.SendKeyDown("ctrl"),
                ModifierAction.SendKeyTap("c", emptyList())
            ),
            sm.onNonModifierKeyTap(Protocol.Keys.C)
        )
        assertEquals(
            listOf(ModifierAction.SendKeyTap("v", emptyList())),
            sm.onNonModifierKeyTap(Protocol.Keys.V)
        )
        assertEquals(
            listOf(ModifierAction.SendKeyUp("ctrl")),
            sm.onModifierRelease(ModifierKey.CTRL, 400L)
        )
        assertEquals(ModifierVisualState.IDLE, sm.visualState(ModifierKey.CTRL))

        // Path B: Hold threshold timer fires first
        sm.onModifierPress(ModifierKey.SHIFT, 500L)
        assertEquals(
            listOf(ModifierAction.SendKeyDown("shift")),
            sm.onModifierHoldThreshold(ModifierKey.SHIFT)
        )
        assertEquals(
            listOf(ModifierAction.SendKeyTap("a", emptyList())),
            sm.onNonModifierKeyTap(Protocol.Keys.A)
        )
        assertEquals(
            listOf(ModifierAction.SendKeyUp("shift")),
            sm.onModifierRelease(ModifierKey.SHIFT, 900L)
        )
        assertEquals(ModifierVisualState.IDLE, sm.visualState(ModifierKey.SHIFT))
    }

    @Test
    fun armedModifierAppliesToHardwareHoldKeyAndReleaseAllResetsEverything() {
        val sm = ModifierStateMachine()

        // Arm Shift then hold Right Arrow (text selection)
        sm.onModifierPress(ModifierKey.SHIFT, 100L)
        sm.onModifierRelease(ModifierKey.SHIFT, 140L)

        assertEquals(
            listOf(
                ModifierAction.SendKeyDown("shift"),
                ModifierAction.SendKeyDown("right")
            ),
            sm.onNonModifierKeyDown(Protocol.Keys.RIGHT)
        )
        // Typematic repeat down while held
        assertEquals(
            listOf(ModifierAction.SendKeyDown("right")),
            sm.onNonModifierKeyDown(Protocol.Keys.RIGHT)
        )
        // Release Right Arrow releases both right and temporary one-shot shift
        assertEquals(
            listOf(
                ModifierAction.SendKeyUp("right"),
                ModifierAction.SendKeyUp("shift")
            ),
            sm.onNonModifierKeyUp(Protocol.Keys.RIGHT)
        )
        assertEquals(ModifierVisualState.IDLE, sm.visualState(ModifierKey.SHIFT))
        assertFalse(sm.hasAnyWireHeldKey())

        // Lock Ctrl + Arm Alt -> releaseAll resets everything cleanly
        sm.onModifierPress(ModifierKey.CTRL, 200L)
        sm.onModifierRelease(ModifierKey.CTRL, 230L)
        sm.onModifierPress(ModifierKey.CTRL, 300L)
        sm.onModifierRelease(ModifierKey.CTRL, 330L)
        sm.onModifierPress(ModifierKey.ALT, 400L)
        sm.onModifierRelease(ModifierKey.ALT, 430L)
        assertEquals(ModifierVisualState.LOCKED, sm.visualState(ModifierKey.CTRL))
        assertEquals(ModifierVisualState.ARMED, sm.visualState(ModifierKey.ALT))

        assertEquals(listOf(ModifierAction.SendReleaseAll), sm.releaseAll())
        assertEquals(ModifierVisualState.IDLE, sm.visualState(ModifierKey.CTRL))
        assertEquals(ModifierVisualState.IDLE, sm.visualState(ModifierKey.ALT))
        assertFalse(sm.hasAnyWireHeldKey())
    }
}
