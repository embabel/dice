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

import com.embabel.dice.proposition.StandingVocabulary
import com.embabel.dice.proposition.SuggestedProposition
import com.embabel.dice.proposition.extraction.PropositionsResult
import com.fasterxml.jackson.annotation.JsonCreator
import com.fasterxml.jackson.annotation.JsonPropertyDescription
import com.fasterxml.jackson.annotation.JsonPropertyOrder
import org.jetbrains.annotations.ApiStatus

/**
 * What the model is asked and how its answer is read: the prompt template, the class the answer is
 * read into (whose JSON schema the model is asked for), and how an answer becomes suggested
 * propositions. The three are one strategy because they only work together: a prompt that asks where
 * each statement stands needs a schema with a field for it, and a reader that knows that field.
 *
 * Why this is a strategy: every field of the answer's schema is something the model must write, so the
 * schema sets the length, and so the time, of every answer. Dice's own format ([FULL]) asks each
 * proposition for confidence, decay, importance, mentions with types and roles, reasoning, grounding
 * and source, with a prompt of about 3,000 tokens written for an assistant's memory of a user. A large
 * model does that well. A small one spends most of its answer on fields it gets wrong; it does better
 * with a short prompt and a few fields, each a short string or a choice among words, which a server can
 * also hold it to with a grammar ([compact]).
 *
 * The template is given an object of type `TemplateModel` named "model", whose `unit` and `language`
 * say which part of the chunk is asked about and in which language to answer. A template set with
 * [com.embabel.dice.proposition.extraction.LlmPropositionExtractor.withTemplate] wins over the
 * format's, so a custom template keeps working; it must ask for the format's answer shape.
 *
 * @param R the class the model's answer is read into
 */
@ApiStatus.Experimental
interface ExtractionFormat<R : Any> {

    /** The template to render, as the template resolver names it (under `prompts/`, without `.jinja`). */
    val template: String

    /** The class the model's answer is read into; its JSON schema is what the model is asked for. */
    val resultType: Class<R>

    /**
     * The suggested propositions in an answer.
     *
     * @param result the model's answer
     * @param unit the unit the answer is about
     * @return the suggested propositions, in the order the model gave them
     */
    fun propositions(result: R, unit: ExtractionUnit): List<SuggestedProposition>

    /**
     * The standing words this format asks the model for, or null when it asks for none ([FULL]). The
     * template gets them as `model.standings`.
     */
    val standings: StandingVocabulary? get() = null

    companion object {

        /** Dice's own prompt, `dice/extract_propositions`. */
        const val FULL_TEMPLATE: String = "dice/extract_propositions"

        /** The short prompt for small models, `dice/extract_propositions_small_model`. */
        const val COMPACT_TEMPLATE: String = "dice/extract_propositions_small_model"

        /** Dice's own prompt ([FULL_TEMPLATE]) and [PropositionsResult], as they come. */
        @JvmStatic
        val FULL: ExtractionFormat<PropositionsResult> = object : ExtractionFormat<PropositionsResult> {
            override val template: String = FULL_TEMPLATE

            override val resultType: Class<PropositionsResult> = PropositionsResult::class.java

            override fun propositions(result: PropositionsResult, unit: ExtractionUnit): List<SuggestedProposition> =
                result.propositions

            override fun toString(): String = "ExtractionFormat.FULL"
        }

        /**
         * The short prompt ([COMPACT_TEMPLATE]) and [CompactPropositionsResult], keeping at most
         * [maxPropositions] of one answer and asking for [standings]' words. See [CompactFormat].
         *
         * @param maxPropositions the most propositions kept from one answer
         * @param standings the standing words the model is asked for
         * @return the format
         */
        @JvmStatic
        @JvmOverloads
        fun compact(
            maxPropositions: Int = CompactFormat.DEFAULT_MAX_PROPOSITIONS,
            standings: StandingVocabulary = StandingVocabulary.DEFAULT,
        ): ExtractionFormat<CompactPropositionsResult> =
            CompactFormat(maxPropositions, standings)
    }
}

/**
 * How sure the source is of what a proposition says: a choice of two words rather than a number.
 *
 * A free number lets a small model write digits without end ("0.9000000…") until the token limit
 * stops it; two words cannot run on, and are all a small model can tell apart reliably anyway.
 *
 * @property confidence the confidence the word stands for
 */
@ApiStatus.Experimental
enum class Certainty(val confidence: Double) {
    /** The source says it plainly. */
    FIRM(0.9),

    /** The source hedges ("I think", "probably", "if nobody objects"). */
    HEDGED(0.5),
    ;

    companion object {

        /**
         * Reads a certainty from JSON, whatever its case.
         *
         * @param word the word the model wrote
         * @return the certainty
         * @throws IllegalArgumentException when the word names none
         */
        @JvmStatic
        @JsonCreator
        fun fromJson(word: String): Certainty =
            entries.firstOrNull { it.name.equals(word.trim(), ignoreCase = true) }
                ?: throw IllegalArgumentException("Not a certainty: $word")
    }
}

/**
 * One proposition as a small model is asked for it.
 *
 * The grounding comes first, so the model copies the source's words before it puts them in its own.
 *
 * The standing is a word, read by the format with its [StandingVocabulary]. The JSON schema the model is
 * given is made from this class, so it cannot list a vocabulary's words: the prompt lists them, and a
 * word outside the vocabulary reads as no standing.
 *
 * @property grounding the words of the unit the proposition rests on, copied exactly
 * @property text what it says, in one short sentence
 * @property standing where it stands: one of the words the prompt lists
 * @property certainty how sure the source is of it
 */
@ApiStatus.Experimental
@JsonPropertyOrder("grounding", "text", "standing", "certainty")
data class CompactProposition(
    @field:JsonPropertyDescription("The words of the turn this rests on, copied exactly")
    val grounding: String,
    @field:JsonPropertyDescription("What it says, in one short sentence")
    val text: String,
    @field:JsonPropertyDescription("Where it stands: one of the standing words the prompt lists")
    val standing: String,
    @field:JsonPropertyDescription("FIRM, or HEDGED where the source hedges")
    val certainty: Certainty,
)

/**
 * A small model's answer: the propositions of one unit.
 *
 * @property propositions the propositions, in the order of the source
 */
@ApiStatus.Experimental
data class CompactPropositionsResult(
    val propositions: List<CompactProposition>,
)

/**
 * The short prompt for small models, answered as [CompactPropositionsResult]. The prompt names the
 * output language, says the grounding is the unit's own words copied, keeps requests and proposals,
 * and asks where each statement stands, in [standings]' words. Each proposition of the answer becomes a
 * [SuggestedProposition] with its text, its grounding as the only grounding string, its standing word read
 * with [standings] as its [SuggestedProposition.standing] (none for a word outside them), and its
 * certainty's confidence. It has no mentions, so entity resolution gets nothing from it, and decay and
 * importance take their defaults. A proposition with blank text or grounding is left out, and at most
 * [maxPropositions] are kept.
 *
 * With mail's words ([StandingVocabulary.DEFAULT]) the prompt is the one it has always been. With an
 * application's own, it lists each word with its description, or its stage when it has none.
 *
 * @property maxPropositions the most propositions kept from one answer
 * @property standings the standing words the model is asked for
 */
@ApiStatus.Experimental
data class CompactFormat @JvmOverloads constructor(
    val maxPropositions: Int = DEFAULT_MAX_PROPOSITIONS,
    override val standings: StandingVocabulary = StandingVocabulary.DEFAULT,
) : ExtractionFormat<CompactPropositionsResult> {

    override val template: String
        get() = ExtractionFormat.COMPACT_TEMPLATE


    init {
        require(maxPropositions > 0) { "maxPropositions must be positive" }
    }

    override val resultType: Class<CompactPropositionsResult>
        get() = CompactPropositionsResult::class.java

    override fun propositions(result: CompactPropositionsResult, unit: ExtractionUnit): List<SuggestedProposition> =
        result.propositions
            .filter { it.text.isNotBlank() && it.grounding.isNotBlank() }
            .take(maxPropositions)
            .map {
                SuggestedProposition(
                    text = it.text.trim(),
                    confidence = it.certainty.confidence,
                    standing = standings.of(it.standing),
                    grounding = listOf(it.grounding.trim()),
                )
            }

    companion object {
        /** The most propositions kept from one answer: one turn rarely says more than eight things. */
        const val DEFAULT_MAX_PROPOSITIONS: Int = 8
    }
}
