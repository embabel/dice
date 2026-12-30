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
package com.embabel.dice.storage.autoconfigure

import com.embabel.agent.api.common.Ai
import com.embabel.common.ai.model.LlmOptions
import com.embabel.common.ai.model.ModelProvider
import com.embabel.common.ai.model.ModelSelectionCriteria
import com.embabel.dice.proposition.PropositionExtractor
import com.embabel.dice.proposition.StandingVocabulary
import com.embabel.dice.proposition.extraction.LlmPropositionExtractor
import com.embabel.dice.proposition.extraction.assembly.CompactFormat
import com.embabel.dice.proposition.extraction.assembly.DroppedPropositionListener
import com.embabel.dice.proposition.extraction.assembly.ExtractionAssembly
import com.embabel.dice.proposition.extraction.assembly.ExtractionLlmTuning
import com.embabel.dice.proposition.extraction.assembly.ExtractionFormat
import com.embabel.dice.proposition.extraction.assembly.ExtractionUnitStrategy
import com.embabel.dice.proposition.extraction.assembly.OutputLanguage
import com.embabel.dice.proposition.extraction.assembly.PerTurnUnits
import com.embabel.dice.proposition.extraction.assembly.PropositionCheck
import com.embabel.dice.storage.autoconfigure.ExtractionProperties.Assembly
import org.jetbrains.annotations.ApiStatus
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean

/**
 * Assembles proposition extraction from strategy beans, as `embabel.dice.extraction.assembly` picks:
 * `default` or `small-model` (see [ExtractionAssembly]).
 *
 * Each strategy of the assembly is its own `@ConditionalOnMissingBean` bean: how chunks are split
 * ([ExtractionUnitStrategy]), the format ([ExtractionFormat]: prompt, answer shape and reader, one
 * bean because they only work together), the output language ([OutputLanguage]) and the model-option
 * tuning ([ExtractionLlmTuning]). An application replaces one and keeps the rest. The small-model
 * format asks for the words of the [StandingVocabulary] bean (`embabel.dice.standings.*`, see
 * [StandingsProperties]), mail's when there is none. The built-in checks
 * follow `embabel.dice.extraction.checks.*`; every [PropositionCheck] bean in the context runs after
 * them, in `@Order`. The [ExtractionAssembly] bean is built from all of these, unless the application
 * declares its own.
 *
 * With `embabel.dice.extraction.llm` set, an [LlmPropositionExtractor] for that model is built with the
 * assembly, told of drops by any [DroppedPropositionListener] bean, unless the application declares its
 * own [PropositionExtractor]. Before it is built, the model's service is checked against what the
 * assembly requires, and startup fails with
 * [com.embabel.dice.proposition.extraction.assembly.UnsupportedExtractionAssemblyException] when it
 * falls short. An application building its own extractor takes the assembly bean, calls `withAssembly`,
 * and can call [ExtractionAssembly.requireSupportedBy] itself.
 */
@ApiStatus.Experimental
@AutoConfiguration
@EnableConfigurationProperties(ExtractionProperties::class)
class PropositionExtractionAutoConfiguration(
    private val props: ExtractionProperties,
) {

    private val logger = LoggerFactory.getLogger(PropositionExtractionAutoConfiguration::class.java)

    private val small get() = props.smallModel

    private val isSmallModel get() = props.assembly == Assembly.SMALL_MODEL

    @Bean
    @ConditionalOnMissingBean(ExtractionUnitStrategy::class)
    fun extractionUnitStrategy(): ExtractionUnitStrategy =
        if (isSmallModel) PerTurnUnits(small.turnsBefore, small.earlierChars) else ExtractionUnitStrategy.WHOLE_CHUNK

    @Bean
    @ConditionalOnMissingBean(ExtractionFormat::class)
    fun extractionFormat(standings: ObjectProvider<StandingVocabulary>): ExtractionFormat<*> =
        if (isSmallModel) {
            CompactFormat(small.maxPropositions, standings.getIfAvailable { StandingVocabulary.DEFAULT })
        } else {
            ExtractionFormat.FULL
        }

    @Bean
    @ConditionalOnMissingBean(OutputLanguage::class)
    fun extractionOutputLanguage(): OutputLanguage {
        val fixed = small.language?.takeIf { it.isNotBlank() }
        return when {
            !isSmallModel -> OutputLanguage.UNSTATED
            fixed == null -> OutputLanguage.OF_SOURCE
            else -> OutputLanguage.fixed(fixed)
        }
    }

    @Bean
    @ConditionalOnMissingBean(ExtractionLlmTuning::class)
    fun extractionLlmTuning(): ExtractionLlmTuning =
        if (isSmallModel) ExtractionLlmTuning.nativeStructuredOutput(small.maxTokens) else ExtractionLlmTuning.AS_GIVEN

    @Bean
    @ConditionalOnMissingBean(ExtractionAssembly::class)
    fun extractionAssembly(
        units: ExtractionUnitStrategy,
        format: ExtractionFormat<*>,
        language: OutputLanguage,
        llm: ExtractionLlmTuning,
        extraChecks: ObjectProvider<PropositionCheck>,
    ): ExtractionAssembly {
        val own = buildList {
            if (props.checks.groundingInSource ?: isSmallModel) add(PropositionCheck.GROUNDING_IN_SOURCE)
            if (props.checks.numbersInSource ?: isSmallModel) add(PropositionCheck.NUMBERS_IN_SOURCE)
        }
        val base = if (isSmallModel) ExtractionAssembly.SMALL_MODEL else ExtractionAssembly.DEFAULT
        val assembly = base
            .withUnits(units)
            .withFormat(format)
            .withLanguage(language)
            .withLlm(llm)
            .withChecks(own + extraChecks.orderedStream().toList())
        logger.info("Proposition extraction assembly: {}", assembly.name)
        return assembly
    }

    @Bean
    @ConditionalOnProperty(prefix = DicePropertyPrefixes.EXTRACTION, name = ["llm"])
    @ConditionalOnMissingBean(PropositionExtractor::class)
    fun llmPropositionExtractor(
        ai: Ai,
        modelProvider: ObjectProvider<ModelProvider>,
        assembly: ExtractionAssembly,
        droppedListener: ObjectProvider<DroppedPropositionListener>,
    ): LlmPropositionExtractor {
        val model = requireNotNull(props.llm)
        if (props.verifyRequirements && assembly.requires.isNotEmpty()) {
            val provider = modelProvider.ifAvailable ?: throw IllegalStateException(
                "Extraction assembly '${assembly.name}' requires ${assembly.requires}, but there is no " +
                    "ModelProvider to check model '$model' against. Set " +
                    "${DicePropertyPrefixes.EXTRACTION}.verify-requirements=false to skip the check.",
            )
            assembly.requireSupportedBy(provider.getLlm(ModelSelectionCriteria.byName(model)))
        }
        val extractor = LlmPropositionExtractor
            .withLlm(LlmOptions.withModel(model))
            .withAi(ai)
            .withAssembly(assembly)
        return droppedListener.ifAvailable?.let(extractor::withDroppedListener) ?: extractor
    }
}
