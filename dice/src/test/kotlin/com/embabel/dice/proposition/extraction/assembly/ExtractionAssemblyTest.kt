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

import com.embabel.dice.proposition.PropositionStanding
import com.embabel.dice.proposition.StandingStage
import com.embabel.dice.proposition.StandingVocabulary
import com.embabel.agent.spi.support.springai.SpringAiLlmService
import com.embabel.agent.spi.support.springai.SpringAiNativeStructuredOutputConfigurer
import com.embabel.common.ai.autoconfig.NativeStructuredOutputCapability
import com.embabel.common.ai.autoconfig.NativeSupport
import com.embabel.common.ai.converters.JacksonOutputConverter
import com.embabel.common.ai.model.LlmOptions
import com.embabel.common.ai.model.NativeStructuredOutputMode
import com.embabel.common.ai.model.getNativeStructuredOutput
import com.embabel.dice.common.SourceAnalysisContext
import com.embabel.dice.common.resolver.AlwaysCreateEntityResolver
import com.embabel.dice.common.support.diceJsonMapper
import com.embabel.dice.proposition.SuggestedProposition
import com.embabel.dice.proposition.extraction.PropositionsResult
import com.embabel.agent.core.DataDictionary
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.ai.chat.model.ChatModel
import tools.jackson.databind.JsonNode

class ExtractionAssemblyTest {

    private val context = SourceAnalysisContext.withContextId("test").withEntityResolver(AlwaysCreateEntityResolver)
        .withSchema(DataDictionary.fromClasses("test"))

    @Test
    fun `DEFAULT is how Dice has always extracted`() {
        val d = ExtractionAssembly.DEFAULT
        assertThat(d.units).isSameAs(ExtractionUnitStrategy.WHOLE_CHUNK)
        assertThat(d.format).isSameAs(ExtractionFormat.FULL)
        assertThat(d.format.template).isEqualTo("dice/extract_propositions")
        assertThat(d.format.resultType).isEqualTo(PropositionsResult::class.java)
        assertThat(d.language).isSameAs(OutputLanguage.UNSTATED)
        assertThat(d.checks).isEmpty()
        assertThat(d.requires).isEmpty()
        val options = LlmOptions.withModel("m")
        assertThat(d.llm.tune(options)).isSameAs(options)
    }

    @Test
    fun `SMALL_MODEL goes turn by turn, compact, checked, and requires native structured output`() {
        val s = ExtractionAssembly.SMALL_MODEL
        assertThat(s.units).isEqualTo(PerTurnUnits(2, 600))
        assertThat(s.format).isEqualTo(CompactFormat(8))
        assertThat(s.format.template).isEqualTo("dice/extract_propositions_small_model")
        assertThat(s.language).isSameAs(OutputLanguage.OF_SOURCE)
        assertThat(s.checks).containsExactly(PropositionCheck.GROUNDING_IN_SOURCE, PropositionCheck.NUMBERS_IN_SOURCE)
        assertThat(s.requires).containsExactly(ExtractionRequirement.NATIVE_STRUCTURED_OUTPUT)
        val tuned = s.llm.tune(LlmOptions.withModel("m"))
        assertThat(tuned.getNativeStructuredOutput()).isEqualTo(NativeStructuredOutputMode.ENABLED)
        assertThat(tuned.maxTokens).isEqualTo(ExtractionAssembly.SMALL_MODEL_MAX_TOKENS)
        assertThat(s.llm.tune(LlmOptions.withModel("m").withMaxTokens(500)).maxTokens).isEqualTo(500)
    }

    @Test
    fun `the checks work with DEFAULT too, opted into`() {
        val d = ExtractionAssembly.DEFAULT.withCheck(PropositionCheck.NUMBERS_IN_SOURCE)
        val unit = ExtractionUnit("Alice hat drei Katzen, geboren 2019.")
        assertThat(d.check(SuggestedProposition(text = "Alice hat seit 2019 Katzen.", confidence = 0.9), unit)).isInstanceOf(PropositionVerdict.Kept::class.java)
        assertThat(d.check(SuggestedProposition(text = "Alice hat seit 2018 Katzen.", confidence = 0.9), unit)).isInstanceOf(PropositionVerdict.Dropped::class.java)
    }

    @Test
    fun `checks run in order and the first drop wins`() {
        val narrowing = PropositionCheck { p, _ -> PropositionVerdict.Kept(p.copy(text = p.text.uppercase())) }
        val seen = ArrayList<String>()
        val recording = PropositionCheck { p, _ -> seen += p.text; PropositionVerdict.Dropped("no") }
        val never = PropositionCheck { _, _ -> error("not reached") }
        val a = ExtractionAssembly("t").withChecks(listOf(narrowing, recording, never))
        assertThat(a.check(SuggestedProposition(text = "oui", confidence = 0.5), ExtractionUnit("oui"))).isEqualTo(PropositionVerdict.Dropped("no"))
        assertThat(seen).containsExactly("OUI")
    }

    @Test
    fun `output language follows the source unless fixed`() {
        val unit = ExtractionUnit("x")
        assertThat(OutputLanguage.OF_SOURCE.languageFor(unit, context)).isEqualTo(OutputLanguage.SAME_AS_TEXT)
        assertThat(OutputLanguage.OF_SOURCE.languageFor(unit, context.withPromptVariables(mapOf("language" to "German")))).isEqualTo("German")
        assertThat(OutputLanguage.fixed("French").languageFor(unit, context)).isEqualTo("French")
        assertThat(OutputLanguage.UNSTATED.languageFor(unit, context)).isNull()
    }

    @Test
    fun `the compact answer becomes suggested propositions, blank ones left out, at most the limit`() {
        val result = CompactPropositionsResult(
            listOf(
                CompactProposition("Können wir verschieben?", "Jonas Weber fragt, ob das Treffen verschoben werden kann.", "ASKED", Certainty.FIRM),
                CompactProposition(" ", "Leer.", "FACT", Certainty.FIRM),
                CompactProposition("wenn niemand widerspricht", "Jonas Weber schlägt Malerbetrieb Nord vor.", "PROPOSED", Certainty.HEDGED),
                CompactProposition("drei", "Drei.", "FACT", Certainty.FIRM),
            ),
        )
        val props = CompactFormat(maxPropositions = 2).propositions(result, ExtractionUnit("x"))
        assertThat(props.map { it.text }).containsExactly("Jonas Weber fragt, ob das Treffen verschoben werden kann.", "Jonas Weber schlägt Malerbetrieb Nord vor.")
        assertThat(props.map { it.standing }).containsExactly(PropositionStanding.ASKED, PropositionStanding.PROPOSED)
        assertThat(props.map { it.reasoning }).containsOnly("")
        assertThat(props.first().toProposition(listOf("chunk-1"), context.contextId).standing).isEqualTo(PropositionStanding.ASKED)
        assertThat(props.map { it.confidence }).containsExactly(0.9, 0.5)
        assertThat(props.map { it.grounding }).containsExactly(listOf("Können wir verschieben?"), listOf("wenn niemand widerspricht"))
        assertThat(props.all { it.mentions.isEmpty() }).isTrue()
    }

    @Test
    fun `standing words are read leniently, and a word outside the vocabulary reads as none`() {
        assertThat(PropositionStanding.of("Under review")).isEqualTo(PropositionStanding.UNDER_REVIEW)
        assertThat(PropositionStanding.of("under-review")).isEqualTo(PropositionStanding.UNDER_REVIEW)
        assertThat(PropositionStanding.of("asked.")).isEqualTo(PropositionStanding.ASKED)
        assertThat(PropositionStanding.of("maybe")).isNull()
        val read = diceJsonMapper().readValue(
            """{"propositions":[{"grounding":"g","text":"t","standing":"agreed","certainty":"hedged"},""" +
                """{"grounding":"h","text":"u","standing":"maybe","certainty":"firm"}]}""",
            CompactPropositionsResult::class.java,
        )
        assertThat(read.propositions.first().certainty).isEqualTo(Certainty.HEDGED)
        val props = CompactFormat().propositions(read, ExtractionUnit("g h"))
        assertThat(props.map { it.text to it.standing }).containsExactly("t" to PropositionStanding.AGREED, "u" to null)
    }

    @Test
    fun `the compact format asks for and reads its vocabulary's words`() {
        val medicine = StandingVocabulary.of(
            PropositionStanding("suspected", StandingStage.OPEN),
            PropositionStanding("ruled out", StandingStage.REJECTED),
        )
        val format = CompactFormat(standings = medicine)
        assertThat(format.standings).isEqualTo(medicine)
        assertThat(ExtractionFormat.FULL.standings).isNull()
        assertThat(CompactFormat().standings).isEqualTo(StandingVocabulary.DEFAULT)
        assertThat(ExtractionAssembly.smallModel(standings = medicine).format.standings).isEqualTo(medicine)
        val result = CompactPropositionsResult(
            listOf(
                CompactProposition("Borreliose ausgeschlossen", "Dr. Kim schließt Borreliose aus.", "ruled-out", Certainty.FIRM),
                CompactProposition("Verdacht", "Dr. Kim vermutet Grippe.", "suspected", Certainty.HEDGED),
                CompactProposition("zugestimmt", "Lea stimmt zu.", "agreed", Certainty.FIRM),
            ),
        )
        val props = format.propositions(result, ExtractionUnit("x"))
        assertThat(props.map { it.standing?.name }).containsExactly("RULED_OUT", "SUSPECTED", null)
        assertThat(props.first().standing?.stage).isEqualTo(StandingStage.REJECTED)
    }

    @Test
    fun `Dice's own answer schema does not ask for a standing, so the default prompt is unchanged`() {
        val schema = JacksonOutputConverter(PropositionsResult::class.java, diceJsonMapper()).jsonSchema
        assertThat(schema).doesNotContain("standing")
        val read = diceJsonMapper().readValue(
            """{"propositions":[{"text":"t","confidence":0.9,"standing":"AGREED"}]}""",
            PropositionsResult::class.java,
        )
        assertThat(read.propositions.single().standing).isNull()
    }

    private fun words(array: JsonNode): List<String> = (0 until array.size()).map { array.get(it).asString() }

    private fun service(support: NativeSupport?, configurer: SpringAiNativeStructuredOutputConfigurer = SpringAiNativeStructuredOutputConfigurer.NOOP) =
        SpringAiLlmService(name = "gemma-small", provider = "local", chatModel = mockk<ChatModel>(), nativeSupport = support, nativeStructuredOutputConfigurer = configurer)

    @Test
    fun `an assembly fails clearly with a model that lacks what it requires`() {
        val declared = service(NativeSupport(NativeStructuredOutputCapability(supported = true)))
        ExtractionAssembly.SMALL_MODEL.requireSupportedBy(declared)
        val configured = service(null, SpringAiNativeStructuredOutputConfigurer { o, _, _, _ -> o })
        ExtractionAssembly.SMALL_MODEL.requireSupportedBy(configured)

        val plain = service(null)
        assertThat(ExtractionAssembly.SMALL_MODEL.missingFrom(plain)).containsExactly(ExtractionRequirement.NATIVE_STRUCTURED_OUTPUT)
        assertThatThrownBy { ExtractionAssembly.SMALL_MODEL.requireSupportedBy(plain) }
            .isInstanceOf(UnsupportedExtractionAssemblyException::class.java)
            .hasMessageContaining("small-model").hasMessageContaining("gemma-small").hasMessageContaining("native structured output")
        val refused = service(NativeSupport(NativeStructuredOutputCapability(supported = false)), SpringAiNativeStructuredOutputConfigurer { o, _, _, _ -> o })
        assertThatThrownBy { ExtractionAssembly.SMALL_MODEL.requireSupportedBy(refused) }.isInstanceOf(UnsupportedExtractionAssemblyException::class.java)

        ExtractionAssembly.DEFAULT.requireSupportedBy(plain)
    }
}
