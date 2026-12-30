// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin

import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import java.util.Locale

object ClipboardSearch {

    private data class Term(
        val pattern: String,
        val exact: Boolean,
        val anchorStart: Boolean,
        val anchorEnd: Boolean,
        val negated: Boolean,
        val caseSensitive: Boolean,
    )

    fun matches(text: String?, mimeTypes: List<String>?, query: String, forceCaseSensitive: Boolean): Boolean {
        val conditions = parse(query, forceCaseSensitive)
        if (conditions.isEmpty()) return true
        val candidates = listOfNotNull(text) + mimeTypes.orEmpty()
        return conditions.all { alternatives ->
            alternatives.any { term ->
                val found = candidates.any { matchesTerm(it, term) }
                found != term.negated
            }
        }
    }

    fun highlight(text: String, query: String, forceCaseSensitive: Boolean, color: Int, maxShownLength: Int = text.length): CharSequence {
        val shownLength = minOf(maxShownLength, text.length)
        val result = SpannableString(text.take(shownLength))
        val terms = parse(query, forceCaseSensitive).flatten().filter { !it.negated }
        if (terms.isEmpty() || shownLength == 0) return result
        for (term in terms) {
            val haystack = if (term.caseSensitive) text else text.lowercase(Locale.ROOT)
            val needle = if (term.caseSensitive) term.pattern else term.pattern.lowercase(Locale.ROOT)
            if (term.exact) {
                for (start in exactOccurrences(haystack, needle, term, shownLength)) {
                    addSpans(result, start, minOf(start + needle.length, shownLength), color)
                }
            } else {
                val positions = subsequencePositions(haystack, needle) ?: continue
                for (position in positions) {
                    if (position < shownLength) addSpans(result, position, position + 1, color)
                }
            }
        }
        return result
    }

    private fun parse(query: String, forceCaseSensitive: Boolean): List<List<Term>> {
        val conditions = mutableListOf<List<Term>>()
        var current: MutableList<Term>? = null
        var orNext = false
        for (rawToken in query.split(Regex("\\s+"))) {
            if (rawToken.isEmpty()) continue
            if (rawToken == "|") {
                orNext = true
                continue
            }
            val alternatives = rawToken.split('|').mapNotNull { parseTerm(it, forceCaseSensitive) }
            if (alternatives.isEmpty()) continue
            if (current == null || !orNext) {
                current = alternatives.toMutableList()
                conditions.add(current)
            } else {
                current.addAll(alternatives)
            }
            orNext = false
        }
        return conditions
    }

    private fun parseTerm(raw: String, forceCaseSensitive: Boolean): Term? {
        var rest = raw
        val negated = rest.startsWith("!")
        if (negated) rest = rest.removePrefix("!")
        val apostrophe = rest.startsWith("'")
        if (apostrophe) rest = rest.removePrefix("'")
        val anchorStart = rest.startsWith("^")
        if (anchorStart) rest = rest.removePrefix("^")
        val anchorEnd = rest.endsWith("$")
        if (anchorEnd) rest = rest.dropLast(1)
        if (rest.isEmpty()) return null
        val exact = apostrophe || anchorStart || anchorEnd || negated
        val caseSensitive = forceCaseSensitive || rest.any { it.isUpperCase() }
        return Term(rest, exact, anchorStart, anchorEnd, negated, caseSensitive)
    }

    private fun matchesTerm(candidate: String, term: Term): Boolean {
        val haystack = if (term.caseSensitive) candidate else candidate.lowercase(Locale.ROOT)
        val needle = if (term.caseSensitive) term.pattern else term.pattern.lowercase(Locale.ROOT)
        if (!term.exact) return subsequencePositions(haystack, needle) != null
        return when {
            term.anchorStart && term.anchorEnd -> haystack == needle
            term.anchorStart -> haystack.startsWith(needle)
            term.anchorEnd -> haystack.endsWith(needle)
            else -> haystack.contains(needle)
        }
    }

    private fun subsequencePositions(haystack: String, needle: String): List<Int>? {
        val positions = mutableListOf<Int>()
        var from = 0
        for (char in needle) {
            val index = haystack.indexOf(char, from)
            if (index < 0) return null
            positions.add(index)
            from = index + 1
        }
        return positions
    }

    private fun exactOccurrences(haystack: String, needle: String, term: Term, shownLength: Int): List<Int> {
        if (shownLength == 0) return emptyList()
        return when {
            term.anchorStart && term.anchorEnd -> if (haystack == needle) listOf(0) else emptyList()
            term.anchorStart -> if (haystack.startsWith(needle)) listOf(0) else emptyList()
            term.anchorEnd -> {
                val start = haystack.length - needle.length
                if (start >= 0 && haystack.endsWith(needle) && start < shownLength) listOf(start) else emptyList()
            }
            else -> {
                val occurrences = mutableListOf<Int>()
                var from = 0
                while (true) {
                    val index = haystack.indexOf(needle, from)
                    if (index < 0 || index >= shownLength) break
                    occurrences.add(index)
                    from = index + 1
                }
                occurrences
            }
        }
    }

    private fun addSpans(target: SpannableString, start: Int, end: Int, color: Int) {
        if (end <= start) return
        target.setSpan(ForegroundColorSpan(color), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        target.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
}
