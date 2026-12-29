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
 * strings must be found in the unit's text (not in the earlier turns, which are there only for sense).
 * Strings that are not found are taken off its grounding.
 *
 * Words are compared by their letters and digits only, after the same folding the mention grounding
 * check uses (Unicode compatibility forms, full case folding, dashes and quotes made plain), so a
 * grounding copied with different spacing, punctuation or case still counts, while one in other words
 * does not. Accents count: "Lösung" is not "Losung".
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
        val source = lettersAndDigits(unit.text)
        val found = proposition.grounding.filter {
            val words = lettersAndDigits(it)
            words.length >= minLength && source.contains(words)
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
}

/**
 * Keeps a proposition only when every number in its text is in the unit's text or in the earlier turns
 * shown with it. A model that turns "Friday" into "Friday 15 May", or a price into one with a currency
 * and cents, has written something nobody did.
 *
 * Numbers are compared as digits: "1,240", "1.240", "1'240" and "1240" are one number, as are "09"
 * and "9". A source that groups thousands with a space ("1 240", common in French) counts both ways, as
 * 1240 and as 1 and 240, and a source's "101,102" counts as 101102 and as 101 and 102, so a list of
 * numbers is read either way. Digits are read after Unicode compatibility folding, so full-width
 * digits ("１２") are the digits 0–9 they stand for; no other digits count. A number written as a word
 * ("twelve") is not seen.
 */
@ApiStatus.Experimental
object NumbersInSource : PropositionCheck {

    /** The reason a proposition with a number not in the source is dropped. */
    const val NUMBER_NOT_IN_SOURCE: String = "number not in source"

    private val NUMBER = Regex("""\d+(?:[.,']\d{3})*""")

    private val SPACE_GROUPED = Regex("""\d+(?:[ \u00A0\u202F\u2009]\d{3})+""")

    private val DIGITS = Regex("""\d+""")

    override fun check(proposition: SuggestedProposition, unit: ExtractionUnit): PropositionVerdict {
        val said = numbersIn(proposition.text)
        if (said.isEmpty()) return PropositionVerdict.Kept(proposition)
        val known = sourceNumbers(unit.textWithEarlier)
        return if (known.containsAll(said)) PropositionVerdict.Kept(proposition) else PropositionVerdict.Dropped(NUMBER_NOT_IN_SOURCE)
    }

    /**
     * The numbers in a text, as digits with no separators and no leading zeros.
     *
     * @param text the text
     * @return its numbers
     */
    @JvmStatic
    fun numbersIn(text: String): Set<String> = digits(NUMBER, text)

    /**
     * The numbers a source holds: as [numbersIn], plus numbers grouped by spaces read as one, plus
     * each run of digits on its own, so separators between numbers in a list do not join them.
     *
     * @param text the source text
     * @return its numbers
     */
    @JvmStatic
    fun sourceNumbers(text: String): Set<String> = numbersIn(text) + digits(SPACE_GROUPED, text) + digits(DIGITS, text)

    private fun digits(pattern: Regex, text: String): Set<String> =
        pattern.findAll(Normalizer.normalize(text, Normalizer.Form.NFKC)).map { m -> m.value.filter { it in '0'..'9' }.trimStart('0').ifEmpty { "0" } }.toSet()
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
