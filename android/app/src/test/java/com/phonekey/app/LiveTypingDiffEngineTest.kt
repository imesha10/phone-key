package com.phonekey.app

import com.phonekey.app.input.LiveEditOp
import com.phonekey.app.input.LiveTypingDiffEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveTypingDiffEngineTest {

    private val s = LiveTypingDiffEngine.SENTINEL

    @Test
    fun incrementalTypingAndBackspacesEmitMinimalDiffs() {
        val engine = LiveTypingDiffEngine()
        assertEquals(s, engine.resetBuffer())

        val r1 = engine.onTextChanged("${s}h")
        assertEquals(listOf(LiveEditOp.InsertText("h")), r1.ops)
        assertFalse(r1.needsBufferRewrite)

        val r2 = engine.onTextChanged("${s}hello")
        assertEquals(listOf(LiveEditOp.InsertText("ello")), r2.ops)
        assertFalse(r2.needsBufferRewrite)

        val r3 = engine.onTextChanged("${s}hel")
        assertEquals(listOf(LiveEditOp.Backspace(2)), r3.ops)
        assertFalse(r3.needsBufferRewrite)
    }

    @Test
    fun backspaceOnEmptyBufferDeletesSentinelAndAlwaysEmitsBackspace() {
        val engine = LiveTypingDiffEngine()
        engine.resetBuffer()

        // First backspace deletes sentinel -> raw text becomes ""
        val r1 = engine.onTextChanged("")
        assertEquals(listOf(LiveEditOp.Backspace(1)), r1.ops)
        assertEquals(s, r1.normalizedText)
        assertTrue(r1.needsBufferRewrite)

        // Second consecutive backspace on empty buffer also emits Backspace(1)
        val r2 = engine.onTextChanged("")
        assertEquals(listOf(LiveEditOp.Backspace(1)), r2.ops)
        assertEquals(s, r2.normalizedText)
        assertTrue(r2.needsBufferRewrite)
    }

    @Test
    fun gboardAutocorrectWordReplacementComputesMinimalPrefixDiff() {
        val engine = LiveTypingDiffEngine()
        engine.resetBuffer()

        engine.onTextChanged("${s}I saw teh")
        // Gboard autocorrects "teh" -> "the "
        val r = engine.onTextChanged("${s}I saw the ")
        assertEquals(
            listOf(
                LiveEditOp.Backspace(2),
                LiveEditOp.InsertText("he ")
            ),
            r.ops
        )
        assertFalse(r.needsBufferRewrite)
        assertEquals("I saw the ", engine.committedText)
    }

    @Test
    fun emojisNeverSplitSurrogatePairsAndCountSingleBackspacePerCodePoint() {
        val engine = LiveTypingDiffEngine()
        engine.resetBuffer()

        val r1 = engine.onTextChanged("${s}Hi 👋")
        assertEquals(listOf(LiveEditOp.InsertText("Hi 👋")), r1.ops)

        // Replace 👋 (U+1F44B) with 👍 (U+1F44D): both share high surrogate \uD83D!
        // Must NOT split the surrogate pair — must backspace 1 code point and insert full 👍.
        val r2 = engine.onTextChanged("${s}Hi 👍")
        assertEquals(
            listOf(
                LiveEditOp.Backspace(1),
                LiveEditOp.InsertText("👍")
            ),
            r2.ops
        )

        // Deleting 👍 must emit exactly 1 backspace, not 2 UTF-16 code units.
        val r3 = engine.onTextChanged("${s}Hi ")
        assertEquals(listOf(LiveEditOp.Backspace(1)), r3.ops)
    }

    @Test
    fun selectAllDeleteAndResetBufferBehaveCleanly() {
        val engine = LiveTypingDiffEngine()
        engine.resetBuffer()
        engine.onTextChanged("${s}hello")

        // User selects all (including sentinel) and hits delete
        val cleared = engine.onTextChanged("")
        assertEquals(listOf(LiveEditOp.Backspace(5)), cleared.ops)
        assertEquals(s, cleared.normalizedText)
        assertTrue(cleared.needsBufferRewrite)

        // Typing then resetting local buffer emits no ops on subsequent fresh input
        engine.onTextChanged("${s}abc")
        assertEquals(s, engine.resetBuffer())
        val fresh = engine.onTextChanged("${s}z")
        assertEquals(listOf(LiveEditOp.InsertText("z")), fresh.ops)
    }
}
