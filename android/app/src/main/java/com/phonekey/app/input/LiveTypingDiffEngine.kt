package com.phonekey.app.input

sealed class LiveEditOp {
    data class Backspace(val count: Int) : LiveEditOp()
    data class InsertText(val text: String) : LiveEditOp()
}

data class LiveDiffResult(
    val ops: List<LiveEditOp>,
    val normalizedText: String,
    val needsBufferRewrite: Boolean
)

/**
 * Computes minimal real-time keystroke/text diffs between Android soft-keyboard
 * buffer mutations (Gboard/Samsung swipe, autocorrect, emoji, backspace) and
 * the PC's text cursor.
 *
 * Uses a leading [SENTINEL] zero-width space (`\u200B`) inside the EditText so
 * pressing Backspace on an otherwise empty buffer deletes the sentinel and
 * reliably emits a `Backspace(1)` to the PC, then restores the sentinel cleanly.
 *
 * All prefix comparisons align on Unicode code points so surrogate-pair emojis
 * are never split mid-pair.
 */
class LiveTypingDiffEngine {

    private var committed: String = ""

    val committedText: String
        get() = committed

    /**
     * Resets the local buffer cleanly without emitting any PC keystrokes.
     * Returns the sentinel string to place in the EditText.
     */
    fun resetBuffer(): String {
        committed = ""
        return SENTINEL
    }

    /**
     * Processes the full EditText contents after a change and computes the
     * exact minimal sequence of [LiveEditOp] operations to send to the PC.
     */
    fun onTextChanged(rawText: String): LiveDiffResult {
        val startsWithSentinel = rawText.startsWith(SENTINEL)
        val actual = rawText.replace(SENTINEL, "")

        // Special case: user pressed Backspace when buffer was empty, deleting the sentinel.
        if (!startsWithSentinel && committed.isEmpty() && actual.isEmpty()) {
            return LiveDiffResult(
                ops = listOf(LiveEditOp.Backspace(1)),
                normalizedText = SENTINEL,
                needsBufferRewrite = true
            )
        }

        val prefixCharLen = commonCodePointPrefixLength(committed, actual)
        val oldSuffix = committed.substring(prefixCharLen)
        val newSuffix = actual.substring(prefixCharLen)

        val ops = mutableListOf<LiveEditOp>()
        if (oldSuffix.isNotEmpty()) {
            val backspaceCount = oldSuffix.codePointCount(0, oldSuffix.length)
            if (backspaceCount > 0) {
                ops.add(LiveEditOp.Backspace(backspaceCount))
            }
        }
        if (newSuffix.isNotEmpty()) {
            ops.add(LiveEditOp.InsertText(newSuffix))
        }

        committed = actual
        val normalized = SENTINEL + actual
        val needsRewrite = rawText != normalized

        return LiveDiffResult(
            ops = ops,
            normalizedText = normalized,
            needsBufferRewrite = needsRewrite
        )
    }

    companion object {
        const val SENTINEL = "\u200B"

        internal fun commonCodePointPrefixLength(a: String, b: String): Int {
            var i = 0
            val minLen = minOf(a.length, b.length)
            while (i < minLen) {
                val cpA = a.codePointAt(i)
                val cpB = b.codePointAt(i)
                if (cpA != cpB) break
                val step = Character.charCount(cpA)
                if (i + step > minLen) break
                i += step
            }
            return i
        }
    }
}
