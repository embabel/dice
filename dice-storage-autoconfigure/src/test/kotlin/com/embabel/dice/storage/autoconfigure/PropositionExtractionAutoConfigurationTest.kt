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
import com.embabel.agent.spi.support.springai.SpringAiLlmService
import com.embabel.common.ai.autoconfig.NativeStructuredOutputCapability
import com.embabel.common.ai.autoconfig.NativeSupport
import com.embabel.common.ai.model.ModelProvider
import com.embabel.common.ai.model.ModelSelectionCriteria
import com.embabel.dice.proposition.PropositionExtractor
import com.embabel.dice.proposition.extraction.LlmPropositionExtractor
import com.embabel.dice.proposition.extraction.assembly.CompactFormat
import com.embabel.dice.proposition.extraction.assembly.ExtractionAssembly
import com.embabel.dice.proposition.extraction.assembly.ExtractionFormat
import com.embabel.dice.proposition.extraction.assembly.ExtractionUnitStrategy
import com.embabel.dice.proposition.extraction.assembly.OutputLanguage
import com.embabel.dice.proposition.extraction.assembly.PerTurnUnits
import com.embabel.dice.proposition.extraction.assembly.PropositionCheck
import com.embabel.dice.proposition.extraction.assembly.PropositionVerdict
import com.embabel.dice.proposition.extraction.assembly.UnsupportedExtractionAssemblyException
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.springframework.ai.chat.model.ChatModel
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.context.properties.bind.validation.BindValidationException
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * Wiring tests for [PropositionExtractionAutoConfiguration]: which assembly each property picks, that
 * an application's own strategy bean wins, and that a model lacking what the assembly requires stops
 * startup.
 */
class PropositionExtractionAutoConfigurationTest {

    private val runner = ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(PropositionExtractionAutoConfiguration::class.java))

    private fun assembly(ctx: org.springframework.context.ApplicationContext) = ctx.getBean(ExtractionAssembly::class.java)

    @Test
    fun `no properties give DEFAULT, exactly`() {
        runner.run { ctx ->
            assertThat(assembly(ctx)).isEqualTo(ExtractionAssembly.DEFAULT)
            assertThat(ctx).doesNotHaveBean(LlmPropositionExtractor::class.java)
        }
    }

    @Test
    fun `small-model gives SMALL_MODEL, tuned by its properties`() {
        runner.withPropertyValues(
            "embabel.dice.extraction.assembly=small-model",
            "embabel.dice.extraction.small-model.turns-before=1",
            "embabel.dice.extraction.small-model.max-propositions=5",
            "embabel.dice.extraction.small-model.language=German",
        ).run { ctx ->
            val a = assembly(ctx)
            assertThat(a.name).isEqualTo("small-model")
            assertThat(a.units).isEqualTo(PerTurnUnits(turnsBefore = 1))
            assertThat(a.format).isEqualTo(CompactFormat(5))
            assertThat(a.checks).containsExactly(PropositionCheck.GROUNDING_IN_SOURCE, PropositionCheck.NUMBERS_IN_SOURCE)
            assertThat(a.requires).isEqualTo(ExtractionAssembly.SMALL_MODEL.requires)
            assertThat(a.language).isNotSameAs(OutputLanguage.OF_SOURCE)
        }
    }

    @Test
    fun `small-model without properties equals SMALL_MODEL`() {
        runner.withPropertyValues("embabel.dice.extraction.assembly=small-model").run { ctx ->
            val a = assembly(ctx)
            assertThat(a.units).isEqualTo(ExtractionAssembly.SMALL_MODEL.units)
            assertThat(a.format).isEqualTo(ExtractionAssembly.SMALL_MODEL.format)
            assertThat(a.language).isSameAs(OutputLanguage.OF_SOURCE)
            assertThat(a.checks).isEqualTo(ExtractionAssembly.SMALL_MODEL.checks)
        }
    }

    @Test
    fun `the checks opt in for default and out for small-model`() {
        runner.withPropertyValues("embabel.dice.extraction.checks.numbers-in-source=true").run { ctx ->
            assertThat(assembly(ctx).checks).containsExactly(PropositionCheck.NUMBERS_IN_SOURCE)
            assertThat(assembly(ctx).format).isSameAs(ExtractionFormat.FULL)
        }
        runner.withPropertyValues("embabel.dice.extraction.assembly=small-model", "embabel.dice.extraction.checks.grounding-in-source=false").run { ctx ->
            assertThat(assembly(ctx).checks).containsExactly(PropositionCheck.NUMBERS_IN_SOURCE)
        }
    }

    @Configuration(proxyBeanMethods = false)
    class OwnStrategies {
        @Bean
        fun units(): ExtractionUnitStrategy = ExtractionUnitStrategy.perTurn(turnsBefore = 4)

        @Bean
        fun extraCheck(): PropositionCheck = PropositionCheck { p, _ -> PropositionVerdict.Kept(p) }
    }

    @Test
    fun `an application's own strategy bean wins, and its checks run after the assembly's`() {
        runner.withUserConfiguration(OwnStrategies::class.java)
            .withPropertyValues("embabel.dice.extraction.assembly=small-model").run { ctx ->
                val a = assembly(ctx)
                assertThat(a.units).isEqualTo(PerTurnUnits(turnsBefore = 4))
                assertThat(a.format).isEqualTo(ExtractionAssembly.SMALL_MODEL.format)
                assertThat(a.checks).hasSize(3).startsWith(PropositionCheck.GROUNDING_IN_SOURCE, PropositionCheck.NUMBERS_IN_SOURCE)
            }
    }

    private fun models(support: NativeSupport?): ModelProvider {
        val service = SpringAiLlmService(name = "local-small", provider = "local", chatModel = mock<ChatModel>(), nativeSupport = support)
        return mock { on { getLlm(any<ModelSelectionCriteria>()) } doReturn service }
    }

    @Configuration(proxyBeanMethods = false)
    class AiOnly {
        @Bean
        fun ai(): Ai = mock()
    }

    @Test
    fun `with a model named, the extractor is built with the assembly`() {
        runner.withUserConfiguration(AiOnly::class.java)
            .withBean(ModelProvider::class.java, { models(NativeSupport(NativeStructuredOutputCapability(supported = true))) })
            .withPropertyValues("embabel.dice.extraction.assembly=small-model", "embabel.dice.extraction.llm=local-small")
            .run { ctx ->
                assertThat(ctx).hasNotFailed()
                assertThat(ctx.getBean(LlmPropositionExtractor::class.java).assembly).isEqualTo(assembly(ctx))
            }
    }

    @Test
    fun `startup fails clearly when the model lacks what the assembly requires`() {
        runner.withUserConfiguration(AiOnly::class.java)
            .withBean(ModelProvider::class.java, { models(null) })
            .withPropertyValues("embabel.dice.extraction.assembly=small-model", "embabel.dice.extraction.llm=local-small")
            .run { ctx ->
                assertThat(ctx).hasFailed()
                assertThat(ctx.startupFailure).rootCause()
                    .isInstanceOf(UnsupportedExtractionAssemblyException::class.java)
                    .hasMessageContaining("local-small").hasMessageContaining("native structured output")
            }
    }

    @Test
    fun `the requirement check can be turned off, and DEFAULT requires nothing`() {
        runner.withUserConfiguration(AiOnly::class.java)
            .withBean(ModelProvider::class.java, { models(null) })
            .withPropertyValues(
                "embabel.dice.extraction.assembly=small-model",
                "embabel.dice.extraction.llm=local-small",
                "embabel.dice.extraction.verify-requirements=false",
            ).run { ctx -> assertThat(ctx).hasNotFailed() }
        runner.withUserConfiguration(AiOnly::class.java)
            .withPropertyValues("embabel.dice.extraction.llm=big")
            .run { ctx -> assertThat(ctx).hasSingleBean(LlmPropositionExtractor::class.java) }
    }

    @Configuration(proxyBeanMethods = false)
    class OwnAssemblyAndExtractor {
        @Bean
        fun assembly(): ExtractionAssembly = ExtractionAssembly.DEFAULT.withName("own")

        @Bean
        fun extractor(): PropositionExtractor = mock()
    }

    @Test
    fun `an application's own assembly and extractor beans win`() {
        runner.withUserConfiguration(AiOnly::class.java, OwnAssemblyAndExtractor::class.java)
            .withBean(ModelProvider::class.java, { models(null) })
            .withPropertyValues("embabel.dice.extraction.assembly=small-model", "embabel.dice.extraction.llm=local-small")
            .run { ctx ->
                assertThat(ctx).hasNotFailed()
                assertThat(assembly(ctx).name).isEqualTo("own")
                assertThat(ctx).hasSingleBean(PropositionExtractor::class.java)
                assertThat(ctx).doesNotHaveBean(LlmPropositionExtractor::class.java)
            }
    }

    @Test
    fun `out-of-range small-model settings fail validation at startup`() {
        runner.withPropertyValues("embabel.dice.extraction.small-model.max-tokens=0").run { ctx ->
            assertThat(ctx).hasFailed()
            assertThat(ctx.startupFailure).rootCause().isInstanceOf(BindValidationException::class.java)
                .hasMessageContaining("maxTokens")
        }
    }

    @Test
    fun `startup fails clearly when there is no ModelProvider to check the model against`() {
        runner.withUserConfiguration(AiOnly::class.java)
            .withPropertyValues("embabel.dice.extraction.assembly=small-model", "embabel.dice.extraction.llm=local-small")
            .run { ctx ->
                assertThat(ctx).hasFailed()
                assertThat(ctx.startupFailure).rootCause().isInstanceOf(IllegalStateException::class.java)
                    .hasMessageContaining("no ModelProvider").hasMessageContaining("verify-requirements=false")
            }
    }
}
