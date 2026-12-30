// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard

import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import helium314.keyboard.latin.ClipboardSearch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ClipboardSearchTest {

    private fun matches(text: String?, mime: List<String>? = null, query: String, force: Boolean = false): Boolean =
        ClipboardSearch.matches(text, mime, query, force)

    private fun spans(text: String, query: String, maxShownLength: Int = text.length): SpannableString =
        ClipboardSearch.highlight(text, query, false, HL_COLOR, maxShownLength) as SpannableString

    private fun fgSpans(text: String, query: String, maxShownLength: Int = text.length): Array<ForegroundColorSpan> =
        spans(text, query, maxShownLength).getSpans(0, maxShownLength.coerceAtMost(text.length), ForegroundColorSpan::class.java)

    @Test fun blankQueryMatchesEverything() {
        assertTrue(matches(null, null, ""))
        assertTrue(matches("anything", null, "   "))
        assertTrue(matches(null, listOf("text/plain"), ""))
    }

    @Test fun smartCaseWhenCheckboxOff() {
        assertTrue(matches("Hello World", query = "hello"))
        assertFalse(matches("hello world", query = "Hello"))
        assertTrue(matches("hello Hello", query = "Hello"))
    }

    @Test fun checkboxForcesCaseSensitive() {
        assertTrue(matches("say hello there", query = "hello", force = true))
        assertFalse(matches("say Hello there", query = "hello", force = true))
    }

    @Test fun plainTermIsFuzzySubsequence() {
        assertTrue(matches("aXbXc", query = "abc"))
        assertFalse(matches("acb", query = "abc"))
        assertFalse(matches("abc", query = "abcdef"))
    }

    @Test fun apostropheTermIsExactSubstring() {
        assertFalse(matches("aXbXc", query = "'abc"))
        assertTrue(matches("xabcx", query = "'abc"))
    }

    @Test fun anchors() {
        assertTrue(matches("abcx", query = "^abc"))
        assertFalse(matches("xabc", query = "^abc"))
        assertTrue(matches("xabc", query = "abc$"))
        assertFalse(matches("abcx", query = "abc$"))
        assertTrue(matches("abc", query = "^abc$"))
        assertFalse(matches("xabc", query = "^abc$"))
    }

    @Test fun spacesAreAnd() {
        assertTrue(matches("birds fly south", query = "birds fly"))
        assertFalse(matches("birds only", query = "birds fly"))
    }

    @Test fun barIsOrWithAndWithoutSpaces() {
        assertTrue(matches("hot dog", query = "cat|dog"))
        assertFalse(matches("hot diggity", query = "cat|dog"))
        assertTrue(matches("hot dog", query = "cat | dog"))
        assertFalse(matches("hot diggity", query = "cat | dog"))
        assertTrue(matches("a", query = "a |"))
    }

    @Test fun orBindsInsideAndChain() {
        assertTrue(matches("alpha gamma delta", query = "alpha beta|gamma delta"))
        assertTrue(matches("alpha beta delta", query = "alpha beta|gamma delta"))
        assertFalse(matches("alpha delta", query = "alpha beta|gamma delta"))
    }

    @Test fun negationIsExactNotFuzzy() {
        assertTrue(matches("aXbXc", query = "!abc"))
        assertFalse(matches("xabcx", query = "!abc"))
        assertTrue(matches("aXbXc", query = "!'abc"))
        assertFalse(matches("xabcx", query = "!'abc"))
        assertFalse(matches("abcx", query = "!^abc"))
        assertTrue(matches("xabc", query = "!^abc"))
    }

    @Test fun negationAppliesToMimeTypes() {
        assertFalse(matches(null, listOf("text/plain"), "!a"))
        assertTrue(matches(null, listOf("text/plain"), "!zzz"))
    }

    @Test fun mimeTypeMatchesPositively() {
        assertTrue(matches(null, listOf("text/plain"), "plain"))
        assertFalse(matches(null, listOf("text/plain"), "image"))
    }

    @Test fun operatorOnlyQueryMatchesEverything() {
        for (query in listOf("|", "!", "'", "^", "$", "| |")) {
            assertTrue(matches(null, null, query))
        }
        assertFalse(matches("b", query = "a |"))
    }

    @Test fun highlightExactTerm() {
        val highlighted = spans("xxabcyy", "'abc")
        val found = highlighted.getSpans(0, highlighted.length, ForegroundColorSpan::class.java)
        assertEquals(1, found.size)
        assertEquals(2, highlighted.getSpanStart(found[0]))
        assertEquals(5, highlighted.getSpanEnd(found[0]))
    }

    @Test fun highlightBlankQueryHasNoSpansAndTruncates() {
        val highlighted = spans("hello", "", 3)
        assertEquals("hel", highlighted.toString())
        assertEquals(0, highlighted.getSpans(0, highlighted.length, ForegroundColorSpan::class.java).size)
    }

    @Test fun highlightSuffixComputedOnFullTextNotAtCut() {
        val text = "x".repeat(1500) + "abc"
        assertEquals(0, fgSpans(text, "abc$", 1000).size)
        val full = spans(text, "abc$", text.length)
        val found = full.getSpans(0, full.length, ForegroundColorSpan::class.java)
        assertEquals(1, found.size)
        assertEquals(1500, full.getSpanStart(found[0]))
    }

    @Test fun highlightFuzzyPastShownCut() {
        val text = "a" + "x".repeat(1200) + "b" + "x".repeat(300) + "c"
        val highlighted = spans(text, "abc", 1000)
        assertEquals(1000, highlighted.length)
        val found = highlighted.getSpans(0, highlighted.length, ForegroundColorSpan::class.java)
        assertEquals(1, found.size)
        assertEquals(0, highlighted.getSpanStart(found[0]))
    }

    private companion object {
        const val HL_COLOR = 0xFF4FC3F7.toInt()
    }
}
