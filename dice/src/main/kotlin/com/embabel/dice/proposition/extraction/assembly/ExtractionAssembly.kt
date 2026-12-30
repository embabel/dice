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

import com.embabel.agent.spi.LlmService
import com.embabel.dice.proposition.StandingVocabulary
import com.embabel.dice.proposition.SuggestedProposition
import org.jetbrains.annotations.ApiStatus

/**
 * The strategies one proposition extraction is assembled from: how a chunk is split into units, the
 * format (prompt, answer shape and how the answer is read, which only work together), the output
 * language, which checks each proposition must pass, and how the model options are adjusted. Units,
 * language and checks mix freely with any format.
 *
 * Two assemblies are well known. [DEFAULT] is how Dice has always extracted: the whole chunk, Dice's
 * own prompt and [com.embabel.dice.proposition.extraction.PropositionsResult], no checks. Its checks
 * are off so it stays as it was, but [GroundingInSource] and [NumbersInSource] work with it too:
 * `DEFAULT.withCheck(PropositionCheck.NUMBERS_IN_SOURCE)`. [SMALL_MODEL]
 * is for small local models (a few billion parameters): one turn per call with the two before it for
 * sense, a short prompt that names the output language and asks where each statement stands, a compact
 * answer the server holds the model to, and every grounding and number checked against the source. It
 * [requires] native structured output; [requireSupportedBy] says whether a model's service has it.
 * [smallModel] builds a variant of it; the `withX` methods change one strategy of any assembly.
 *
 * An assembly is a plain value, built without Spring. With Spring Boot, `embabel.dice.extraction.assembly`
 * picks one, and each of its strategies is a bean an application can replace.
 *
 * @property name a name for logs
 * @property units how a chunk is split into units, one call each
 * @property format the prompt, the answer's shape, and how the answer becomes suggested propositions
 * @property language the language the propositions are to be written in
 * @property checks what each suggested proposition must pass, in order; the first to drop it wins
 * @property llm how the model options of each call are adjusted
 * @property requires what the model's service must support for this assembly to work as intended
 */
@ApiStatus.Experimental
data class ExtractionAssembly(
    val name: String,
    val units: ExtractionUnitStrategy = ExtractionUnitStrategy.WHOLE_CHUNK,
    val format: ExtractionFormat<*> = ExtractionFormat.FULL,
    val language: OutputLanguage = OutputLanguage.UNSTATED,
    val checks: List<PropositionCheck> = emptyList(),
    val llm: ExtractionLlmTuning = ExtractionLlmTuning.AS_GIVEN,
    val requires: Set<ExtractionRequirement> = emptySet(),
) {

    /** This assembly with another name. */
    fun withName(name: String): ExtractionAssembly = copy(name = name)

    /** This assembly with another way of splitting chunks into units. */
    fun withUnits(units: ExtractionUnitStrategy): ExtractionAssembly = copy(units = units)

    /** This assembly with another format: prompt, answer shape and reader together. */
    fun withFormat(format: ExtractionFormat<*>): ExtractionAssembly = copy(format = format)

    /** This assembly asking for another output language. */
    fun withLanguage(language: OutputLanguage): ExtractionAssembly = copy(language = language)

    /** This assembly with these checks in place of its own. */
    fun withChecks(checks: List<PropositionCheck>): ExtractionAssembly = copy(checks = checks.toList())

    /** This assembly with one more check, run after its own. */
    fun withCheck(check: PropositionCheck): ExtractionAssembly = copy(checks = checks + check)

    /** This assembly with another adjustment of the model options. */
    fun withLlm(llm: ExtractionLlmTuning): ExtractionAssembly = copy(llm = llm)

    /** This assembly with these requirements in place of its own. */
    fun withRequirements(requires: Set<ExtractionRequirement>): ExtractionAssembly = copy(requires = requires.toSet())

    /**
     * What a model's service lacks of [requires].
     *
     * @param llm the model's service
     * @return the requirements it does not meet; empty when it meets them all
     */
    fun missingFrom(llm: LlmService<*>): Set<ExtractionRequirement> = requires.filterNot { it.isMetBy(llm) }.toSet()

    /**
     * Fails when a model's service lacks something this assembly [requires]: call it where the model is
     * chosen, so a wrong pairing stops at startup rather than giving worse propositions quietly.
     *
     * @param llm the model's service
     * @throws UnsupportedExtractionAssemblyException naming the assembly, the model and what it lacks
     */
    fun requireSupportedBy(llm: LlmService<*>) {
        val missing = missingFrom(llm)
        if (missing.isNotEmpty()) throw UnsupportedExtractionAssemblyException(name, llm.name, missing)
    }

    /**
     * Runs [checks] on a proposition, in order.
     *
     * @param proposition the proposition as the model suggested it
     * @param unit the unit it was extracted from
     * @return the proposition as the last check kept it, or the first drop
     */
    fun check(proposition: SuggestedProposition, unit: ExtractionUnit): PropositionVerdict {
        var current = proposition
        for (check in checks) {
            when (val verdict = check.check(current, unit)) {
                is PropositionVerdict.Dropped -> return verdict
                is PropositionVerdict.Kept -> current = verdict.proposition
            }
        }
        return PropositionVerdict.Kept(current)
    }

    override fun toString(): String = "ExtractionAssembly($name)"

    companion object {

        /** How Dice has always extracted: one call per chunk, Dice's own prompt and answer, no checks. */
        @JvmField
        val DEFAULT: ExtractionAssembly = ExtractionAssembly(name = "default")

        /** [smallModel] with its defaults. */
        @JvmField
        val SMALL_MODEL: ExtractionAssembly = smallModel()

        /**
         * The assembly for small local models.
         *
         * - Units: one turn per call ([PerTurnUnits]), with [turnsBefore] turns before it for sense, each
         *   cut to [earlierChars] characters. A chunk with no turns found is one unit.
         * - Format: [CompactFormat]: a prompt a few hundred tokens long that names the output
         *   language, says the grounding is the turn's own words copied, keeps requests and proposals,
         *   and asks where each statement stands, in [standings]' words
         *   ([com.embabel.dice.proposition.PropositionStanding]); answered as
         *   [CompactPropositionsResult] (grounding first, text, standing, certainty), at most
         *   [maxPropositions] per turn.
         * - Language: [language], by default the source's ([OutputLanguage.OF_SOURCE]).
         * - Checks: [GroundingInSource], then [NumbersInSource].
         * - Model options: native structured output on, so a server that supports it holds the model to
         *   the schema, and at most [maxTokens] per answer unless the options say otherwise.
         * - Requires: [ExtractionRequirement.NATIVE_STRUCTURED_OUTPUT].
         *
         * @param turnsBefore turns shown before each, for sense
         * @param earlierChars the most characters of each earlier turn shown
         * @param maxPropositions the most propositions kept from one turn
         * @param maxTokens the most tokens of one answer, unless the model options set a limit
         * @param language the output language
         * @param reader how the turns of a chunk are found
         * @param standings the standing words the model is asked for; mail's unless given
         * @return the assembly
         */
        @JvmStatic
        @JvmOverloads
        fun smallModel(
            turnsBefore: Int = PerTurnUnits.DEFAULT_TURNS_BEFORE,
            earlierChars: Int = PerTurnUnits.DEFAULT_EARLIER_CHARS,
            maxPropositions: Int = CompactFormat.DEFAULT_MAX_PROPOSITIONS,
            maxTokens: Int = SMALL_MODEL_MAX_TOKENS,
            language: OutputLanguage = OutputLanguage.OF_SOURCE,
            reader: TurnReader = TurnReader.DEFAULT,
            standings: StandingVocabulary = StandingVocabulary.DEFAULT,
        ): ExtractionAssembly = ExtractionAssembly(
            name = "small-model",
            units = PerTurnUnits(turnsBefore, earlierChars, reader),
            format = CompactFormat(maxPropositions, standings),
            language = language,
            checks = listOf(PropositionCheck.GROUNDING_IN_SOURCE, PropositionCheck.NUMBERS_IN_SOURCE),
            llm = ExtractionLlmTuning.nativeStructuredOutput(maxTokens),
            requires = setOf(ExtractionRequirement.NATIVE_STRUCTURED_OUTPUT),
        )

        /** The most tokens of one small-model answer: a model that loops is stopped, not waited for. */
        const val SMALL_MODEL_MAX_TOKENS: Int = 3_000
    }
}
