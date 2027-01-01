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
package com.embabel.dice.proposition.revision

import com.embabel.dice.common.NegationCues
import com.embabel.dice.proposition.EntityMention
import com.embabel.dice.proposition.Proposition
import java.math.BigDecimal
import java.util.Locale

/**
 * A cheap check the reviser runs before it folds a new proposition into a stored one, whatever
 * says they match: the same words, a high embedding score or an IDENTICAL answer. A fold can't be
 * undone, so any of these differences keeps the two apart:
 *
 * - **Entities.** When both name entities, each entity of one must be an entity of the other. Roles
 *   are ignored, so "Alice sent the contract" and "The contract was sent by Alice" agree. When
 *   either names none, entities can't tell them apart.
 * - **Numbers and dates** ([quantities]). "3 contracts" and "4 contracts" differ, as do "Monday" and
 *   "Tuesday", and a text with a date and one without.
 * - **Negation.** One carries a negation or cessation cue and the other doesn't
 *   ([NegationCues]).
 *
 * It is a lexical check, not a semantic one. It errs towards keeping two propositions apart, since
 * that loses nothing: "2 TB" and "2000 GB" count as different.
 */
internal object FoldGuard {

    /**
     * Whether the new proposition may fold into the stored one.
     *
     * @param stored the stored proposition
     * @param new the new proposition
     * @return true when nothing this guard checks tells them apart
     */
    fun allowsFold(stored: Proposition, new: Proposition): Boolean = reasonAgainst(stored, new) == null

    /**
     * What tells the two apart, for the log, or null when nothing does.
     *
     * @param stored the stored proposition
     * @param new the new proposition
     * @return a short reason, or null when the fold may go ahead
     */
    fun reasonAgainst(stored: Proposition, new: Proposition): String? = when {
        !sameMentions(stored.mentions, new.mentions) -> "different entities"
        quantities(stored.text) != quantities(new.text) -> "different numbers or dates"
        NegationCues.containsNegation(stored.text) != NegationCues.containsNegation(new.text) -> "opposite polarity"
        else -> null
    }

    /**
     * Whether two mentions name the same entity: the same resolved id when both are resolved,
     * otherwise the same span, case ignored.
     */
    fun sameEntity(a: EntityMention, b: EntityMention): Boolean =
        if (a.resolvedId != null && b.resolvedId != null) {
            a.resolvedId == b.resolvedId
        } else {
            a.span.equals(b.span, ignoreCase = true)
        }

    /**
     * Whether two mention lists name the same entities, roles aside. True when either is empty,
     * since then there is nothing to compare.
     */
    fun sameMentions(a: List<EntityMention>, b: List<EntityMention>): Boolean {
        if (a.isEmpty() || b.isEmpty()) return true
        return a.all { x -> b.any { sameEntity(x, it) } } && b.all { y -> a.any { sameEntity(it, y) } }
    }

    /**
     * The numbers, amounts and dates in [text], normalised and sorted.
     *
     * A number keeps its minus sign, before or after a currency symbol, so "-5" and "5" differ and
     * "-$5" and "$-5" agree. It loses its thousands separators and trailing zeros after the decimal
     * point, so "$1,200.00" and "$1200" agree. A currency symbol before it and a known unit after it,
     * with or without a space, are part of it, so "3TB" and "3 TB" agree. An ordinal suffix is
     * dropped. The words "two" to "twelve" and the tens "twenty" to "ninety" count as their numbers,
     * so "two cats" and "2 cats" agree. Month and weekday names count, and so do "today", "tonight",
     * "tomorrow" and "yesterday". "May" and "March" count as months only next to a number, since both
     * are also common words.
     *
     * @param text a proposition's text
     * @return the quantities, sorted
     */
    fun quantities(text: String): List<String> {
        val lower = text.lowercase(Locale.ROOT)
        val numbers = NUMBER.findAll(lower).map { match ->
            val currency = match.groupValues[2]
            val sign = if (match.groupValues[1].isEmpty() && match.groupValues[3].isEmpty()) "" else "-"
            val value = sign + normalise(match.groupValues[4])
            val unit = match.groupValues[5].let { UNIT_SYNONYMS[it] ?: it }.takeIf { it in UNITS }
            "$currency$value" + (unit?.let { " $it" } ?: "")
        }
        val words = WORD.findAll(lower).map { it.value }.toList()
        val dates = words.mapNotNull { DATE_WORDS[it] }
        val counts = words.mapNotNull { NUMBER_WORDS[it] }
        val mays = MAY_DATE.findAll(lower).map { "month:5" }
        val marches = MARCH_DATE.findAll(lower).map { "month:3" }
        return (numbers + dates + counts + mays + marches).sorted().toList()
    }

    private fun normalise(number: String): String {
        val plain = number.replace(",", "")
        return runCatching { BigDecimal(plain).stripTrailingZeros().toPlainString() }.getOrDefault(plain)
    }

    private val WORD = Regex("\\p{L}+")

    /**
     * An optional currency symbol, an optional minus sign before or after it ("-$5", "$-5"), a number
     * with optional thousands separators and decimals, and the word right after it, with or without a
     * space. The word counts only when it is a known unit. A dash right after a letter or digit is a hyphen, not a sign, so
     * "3-5" and "COVID-19" carry no negative number.
     */
    private val NUMBER = Regex(
        "(?:((?<![\\p{L}\\d])[-\u2212])?([\$€£¥₹])\\s?)?((?<![\\p{L}\\d])[-\u2212])?(\\d{1,3}(?:,\\d{3})+(?:\\.\\d+)?|\\d+(?:\\.\\d+)?)(?:st|nd|rd|th)?\\s?([a-z%]+)?",
    )

    /** "May" is a month only next to a number, since it is also a verb. */
    private val MAY_DATE = Regex("\\bmay\\s+\\d|\\d(?:st|nd|rd|th)?\\s+(?:of\\s+)?may\\b")

    /** "March" is a month only next to a number, since it is also a verb. */
    private val MARCH_DATE = Regex("\\bmarch\\s+\\d|\\d(?:st|nd|rd|th)?\\s+(?:of\\s+)?march\\b")

    private val UNIT_SYNONYMS = mapOf(
        "percent" to "%", "bytes" to "b", "byte" to "b",
        "hrs" to "h", "hr" to "h", "hour" to "h", "hours" to "h",
        "mins" to "min", "minute" to "min", "minutes" to "min",
        "secs" to "s", "sec" to "s", "second" to "s", "seconds" to "s",
        "day" to "days", "week" to "weeks", "month" to "months", "year" to "years",
        "dollar" to "dollars", "euro" to "euros", "pound" to "pounds",
        "kilometre" to "km", "kilometres" to "km", "kilometer" to "km", "kilometers" to "km",
        "kilo" to "kg", "kilos" to "kg", "kilogram" to "kg", "kilograms" to "kg",
        "mile" to "miles", "lbs" to "lb", "thousand" to "k", "million" to "m", "billion" to "bn",
    )

    private val UNITS = setOf(
        "%", "b", "kb", "mb", "gb", "tb", "pb", "k", "m", "bn",
        "h", "min", "s", "ms", "am", "pm", "days", "weeks", "months", "years",
        "km", "cm", "mm", "mi", "miles", "kg", "g", "mg", "lb", "oz", "l", "ml",
        "dollars", "euros", "pounds", "usd", "aud", "eur", "gbp", "x",
    )

    private val NUMBER_WORDS: Map<String, String> =
        listOf("two", "three", "four", "five", "six", "seven", "eight", "nine", "ten", "eleven", "twelve")
            .mapIndexed { i, word -> word to (i + 2).toString() }
            .toMap() +
            listOf("twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety")
                .mapIndexed { i, word -> word to ((i + 2) * 10).toString() }

    private val DATE_WORDS: Map<String, String> = buildMap {
        listOf("january", "february", null, "april", null, "june", "july", "august", "september", "october", "november", "december")
            .forEachIndexed { i, month -> if (month != null) put(month, "month:${i + 1}") }
        listOf("jan", "feb", "mar", "apr", null, "jun", "jul", "aug", "sep", "oct", "nov", "dec")
            .forEachIndexed { i, month -> if (month != null) put(month, "month:${i + 1}") }
        put("sept", "month:9")
        listOf("monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday")
            .forEachIndexed { i, day -> put(day, "day:${i + 1}") }
        listOf("yesterday", "today", "tonight", "tomorrow").forEach { put(it, "relative:$it") }
    }
}
