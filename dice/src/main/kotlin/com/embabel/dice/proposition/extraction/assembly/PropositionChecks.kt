/*
 * Copyright 2024-2026 Embabel Pty Ltd.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.embabel.dice.proposition.extraction.assembly

import com.embabel.agent.rag.model.Chunk
import com.embabel.dice.pipeline.MentionGrounding
import com.embabel.dice.proposition.SuggestedProposition
import org.jetbrains.annotations.ApiStatus
import java.text.Normalizer

/**
 * What a [PropositionCheck] makes of a suggested proposition: keep it (perhaps changed) or drop it.
 */
@ApiStatus.Experimental
sealed interface PropositionVerdict {

    /**
     * Keep the proposition.
     *
     * @property proposition the proposition to keep, which a check may have narrowed (its grounding, say)
     */
    data class Kept(val proposition: SuggestedProposition) : PropositionVerdict

    /**
     * Drop the proposition.
     *
     * @property reason why, in a few words, for logs and measurements
     */
    data class Dropped(val reason: String) : PropositionVerdict
}

/**
 * Checks a suggested proposition against the unit it was extracted from, before it leaves the extractor.
 *
 * Why this is a strategy: what a model writes is not evidence until it is checked against the source.
 * A small model writes numbers, times and dates nobody wrote, and "grounding" that is its own summary
 * rather than the source's words. Such checks are cheap in code and catch what a prompt cannot
 * prevent. A large model needs them less, and the default runs none, so it stays as it was.
 */
@ApiStatus.Experimental
fun interface PropositionCheck {

    /**
     * Checks one proposition.
     *
     * @param proposition the proposition as the model suggested it (after earlier checks)
     * @param unit the unit it was extracted from
     * @return whether to keep it, and in what form
     */
    fun check(proposition: SuggestedProposition, unit: ExtractionUnit): PropositionVerdict

    companion object {

        /** [GroundingInSource] with its defaults. */
        @JvmField
        val GROUNDING_IN_SOURCE: PropositionCheck = GroundingInSource()

        /** [NumbersInSource]. */
        @JvmField
        val NUMBERS_IN_SOURCE: PropositionCheck = NumbersInSource
    }
}

/**
 * Keeps a proposition only when its grounding is the unit's own words: at least one of its grounding
 * strings must be found in the unit's text (not in the earlier turns, which are there only for sense)
 * as a whole run of words. Strings that are not found are taken off its grounding.
 *
 * Words are compared by their letters and digits only, after the same folding the mention grounding
 * check uses (Unicode compatibility forms, full case folding, dashes and quotes made plain), so a
 * grounding copied with different spacing, punctuation or case still counts, while one in other words
 * does not. Accents count: "Lösung" is not "Losung".
 *
 * A grounding string counts only where it starts and ends at a word edge of the source, by the
 * mention grounding check's rule: an edge falls inside a word when the characters on both sides of it
 * in the source are digits, or letters or marks in a script that puts spaces between words (Latin,
 * Cyrillic, Greek, Armenian, Georgian). So "turn" is not found in "I'll return the keys", nor
 * "sprechen" in "besprechen", nor "380" in "3.800". In every other script, such as Chinese, Japanese
 * or Thai, which write no spaces between words, and Korean, Arabic, Hebrew or Devanagari, which
 * attach particles, prefixes or case endings to a word, a string is found anywhere inside the text,
 * as before. A Latin word beside such a script ("用Kotlin写") has edges on both sides.
 *
 * @property minLength the fewest letters and digits a grounding string must have to count: a single
 *   letter is found in any text
 */
@ApiStatus.Experimental
data class GroundingInSource(
    val minLength: Int = DEFAULT_MIN_LENGTH,
) : PropositionCheck {

    init {
        require(minLength > 0) { "minLength must be positive" }
    }

    override fun check(proposition: SuggestedProposition, unit: ExtractionUnit): PropositionVerdict {
        if (proposition.grounding.isEmpty()) return PropositionVerdict.Dropped(NO_GROUNDING)
        val source = Source(unit.text)
        val found = proposition.grounding.filter {
            val words = lettersAndDigits(it)
            words.length >= minLength && source.containsWhole(words)
        }
        return if (found.isEmpty()) {
            PropositionVerdict.Dropped(GROUNDING_NOT_IN_SOURCE)
        } else {
            PropositionVerdict.Kept(if (found.size == proposition.grounding.size) proposition else proposition.copy(grounding = found))
        }
    }

    companion object {
        /** A grounding string must have at least this many letters and digits. */
        const val DEFAULT_MIN_LENGTH: Int = 2

        /** The reason a proposition with no grounding is dropped. */
        const val NO_GROUNDING: String = "no grounding"

        /** The reason a proposition whose grounding is not in its unit is dropped. */
        const val GROUNDING_NOT_IN_SOURCE: String = "grounding not in source"

        /**
         * A text folded as the mention grounding check folds it, with only its letters and digits kept.
         *
         * @param text the text
         * @return its letters and digits, folded
         */
        internal fun lettersAndDigits(text: String): String = buildString {
            MentionGrounding.prepare(text).folded.codePoints().forEach { if (Character.isLetterOrDigit(it)) appendCodePoint(it) }
        }
    }

    /**
     * A source text as its letters and digits, remembering where each came from in the folded text,
     * so a match can be checked for word edges there.
     *
     * @param text the raw source text
     */
    private class Source(text: String) {
        private val prepared = MentionGrounding.prepare(text)
        private val origins = IntArray(prepared.folded.length)
        private val compact: String = buildString {
            val folded = prepared.folded
            var i = 0
            while (i < folded.length) {
                val cp = folded.codePointAt(i)
                if (Character.isLetterOrDigit(cp)) {
                    for (unit in 0 until Character.charCount(cp)) origins[length + unit] = i + unit
                    appendCodePoint(cp)
                }
                i += Character.charCount(cp)
            }
        }

        /**
         * Tells whether an offset in the letters and digits is a word edge of the source.
         *
         * @param offset the offset between two letters or digits
         * @return true at either end, or where the mention grounding check sees no split word at some
         *   offset of the folded text between the two, so a combining mark left between letters, as in
         *   a stressed Russian vowel, keeps the word whole
         */
        private fun isEdge(offset: Int): Boolean {
            if (offset == 0 || offset == compact.length) return true
            if (Character.isLowSurrogate(compact[offset])) return false
            var at = origins[offset - 1] + 1
            while (at <= origins[offset]) {
                if (!MentionGrounding.splitsWord(prepared, at)) return true
                at += Character.charCount(prepared.folded.codePointAt(at))
            }
            return false
        }

        /**
         * Tells whether letters and digits occur in the source starting and ending at word edges.
         *
         * @param words the grounding's letters and digits
         * @return true when at least one occurrence sits at word edges
         */
        fun containsWhole(words: String): Boolean =
            generateSequence(compact.indexOf(words)) { compact.indexOf(words, it + 1) }
                .takeWhile { it >= 0 }
                .any { isEdge(it) && isEdge(it + words.length) }
    }
}

/**
 * Keeps a proposition only when every number in its text is in the unit's text or in the earlier turns
 * shown with it. A model that turns "Friday" into "Friday 15 May", or a price into one with a currency
 * and cents, has written something nobody did.
 *
 * Numbers are compared by value, so writings that differ only trivially are one number, while a
 * different value is not:
 * - Thousands separators and leading zeros do not count: "1,240", "1.240", "1'240" and "1240" are one
 *   number, as are "09" and "9". A separator followed by exactly three digits groups thousands.
 * - A decimal ("3.5", "3,5": a point or comma followed by other than three digits) is compared by its
 *   value, so trailing zeros do not count: "3.50" is "3.5", "3.0" is "3"; "3.05" and "350" are not.
 * - A time ("8:30", French "8h30") is compared as hours and minutes, the same way: "08:30" is "8:30",
 *   and "10:00" is the hour "10", as a source's "10 Uhr", "10 o'clock" or "10h" is; "10:30" is not. So
 *   "8.30 Uhr" is "8:30" too (and, the one loose case, the decimal "8.3").
 *
 * A source that groups thousands with a space ("1 240", common in French) counts both ways, as
 * 1240 and as 1 and 240, and a source's "101,102" counts as 101102 and as 101 and 102, so a list of
 * numbers is read either way; a source's "3.5" also holds 3 and 5. A proposition's decimal or time is
 * one number, so "3.5" or "10:30" needs that number in the source, not its digits apart. Digits are
 * read after Unicode compatibility folding, so full-width digits ("１２") are the digits 0–9 they stand
 * for; no other digits count. A number written as a word ("twelve") is not seen.
 */
@ApiStatus.Experimental
object NumbersInSource : PropositionCheck {

    /** The reason a proposition with a number not in the source is dropped. */
    const val NUMBER_NOT_IN_SOURCE: String = "number not in source"

    /**
     * A time (groups 1 and 2), a decimal (groups 3 and 4), or a whole number with any thousands
     * separators, tried in that order at each place. A decimal's fraction is not exactly three digits
     * (that groups thousands), and neither a time nor a decimal is part of a longer dotted run such as
     * a date ("15.05.2026") or a version ("2.1.3").
     */
    private val NUMBER = Regex(
        """(?<![\d.,:])(\d{1,2})[:h](\d{2})(?!\d)""" +
            """|(?<![\d.,])(\d+)[.,](?!\d{3}(?!\d))(\d+)(?![.,]?\d)""" +
            """|\d+(?:[.,']\d{3})*""",
    )

    private val SPACE_GROUPED = Regex("""\d+(?:[ \u00A0\u202F\u2009]\d{3})+""")

    private val DIGITS = Regex("""\d+""")

    override fun check(proposition: SuggestedProposition, unit: ExtractionUnit): PropositionVerdict {
        val said = numbersIn(proposition.text)
        if (said.isEmpty()) return PropositionVerdict.Kept(proposition)
        val known = sourceNumbers(unit.textWithEarlier)
        return if (known.containsAll(said)) PropositionVerdict.Kept(proposition) else PropositionVerdict.Dropped(NUMBER_NOT_IN_SOURCE)
    }

    /**
     * The numbers in a text, by value: a whole number as digits with no separators and no leading
     * zeros, a decimal or time as its whole part, a point, and its fraction or minutes with no trailing
     * zeros ("3.50" is "3.5", "08:30" is "8.3", "10:00" is "10").
     *
     * @param text the text
     * @return its numbers
     */
    @JvmStatic
    fun numbersIn(text: String): Set<String> =
        NUMBER.findAll(nfkc(text)).map { m ->
            val whole = m.groups[1] ?: m.groups[3]
            val fraction = (m.groups[2] ?: m.groups[4])?.value?.trimEnd('0')
            if (whole == null || fraction == null) {
                plain(m.value)
            } else if (fraction.isEmpty()) {
                plain(whole.value)
            } else {
                plain(whole.value) + "." + fraction
            }
        }.toSet()

    /**
     * The numbers a source holds: as [numbersIn], plus numbers grouped by spaces read as one, plus
     * each run of digits on its own, so separators between numbers in a list do not join them (and a
     * source's "3.5" holds 3 and 5 as well as 3.5).
     *
     * @param text the source text
     * @return its numbers
     */
    @JvmStatic
    fun sourceNumbers(text: String): Set<String> = numbersIn(text) + digits(SPACE_GROUPED, text) + digits(DIGITS, text)

    private fun digits(pattern: Regex, text: String): Set<String> = pattern.findAll(nfkc(text)).map { plain(it.value) }.toSet()

    private fun plain(number: String): String = number.filter { it in '0'..'9' }.trimStart('0').ifEmpty { "0" }

    private fun nfkc(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKC)
}

/**
 * Told of each proposition a check drops, for logs and measurements.
 */
@ApiStatus.Experimental
fun interface DroppedPropositionListener {

    /**
     * A proposition was dropped.
     *
     * @param proposition the proposition as the model suggested it (after earlier checks)
     * @param reason why, as the check said
     * @param chunk the chunk it was extracted from
     * @param unit the unit of that chunk it was extracted from
     */
    fun dropped(proposition: SuggestedProposition, reason: String, chunk: Chunk, unit: ExtractionUnit)
}
