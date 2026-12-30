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
import com.embabel.agent.api.common.Ai
import com.embabel.agent.api.common.CreationExample
import com.embabel.agent.api.common.PromptRunner
import com.embabel.agent.core.DataDictionary
import com.embabel.agent.rag.model.Chunk
import com.embabel.common.ai.converters.JacksonOutputConverter
import com.embabel.common.ai.model.LlmOptions
import com.embabel.common.ai.model.NativeStructuredOutputMode
import com.embabel.common.ai.model.getNativeStructuredOutput
import com.embabel.common.textio.template.JinjaProperties
import com.embabel.common.textio.template.JinjavaTemplateRenderer
import com.embabel.dice.common.SchemaAdherence
import com.embabel.dice.common.SourceAnalysisContext
import com.embabel.dice.common.Resolutions
import com.embabel.dice.common.SuggestedEntityResolution
import com.embabel.dice.common.support.diceJsonMapper
import com.embabel.dice.common.resolver.AlwaysCreateEntityResolver
import com.embabel.dice.proposition.SuggestedProposition
import com.embabel.dice.proposition.extraction.ExtractionPerspective
import com.embabel.dice.proposition.extraction.LlmPropositionExtractor
import com.embabel.dice.proposition.extraction.PropositionsResult
import com.embabel.dice.proposition.extraction.TemplateModel
import com.embabel.dice.proposition.StandingStage
import com.embabel.dice.proposition.StandingVocabulary
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.core.io.DefaultResourceLoader

/**
 * How [LlmPropositionExtractor] runs an [ExtractionAssembly], with a made-up model.
 */
class LlmPropositionExtractorAssemblyTest {

    private val renderer = JinjavaTemplateRenderer(
        jinja = JinjaProperties(prefix = "classpath:/prompts/", suffix = ".jinja"),
        resourceLoader = DefaultResourceLoader(),
    )

    private val context = SourceAnalysisContext.withContextId("test").withEntityResolver(AlwaysCreateEntityResolver)
        .withSchema(DataDictionary.fromClasses("test"))

    /** One call the made-up model was asked. */
    private class Call(val options: LlmOptions, val type: Class<*>, val template: String, val model: Map<String, Any>, val examples: Any?)

    /** A made-up [Ai] answering each call with [answer] and recording it. */
    private fun ai(calls: MutableList<Call>, answer: (Class<*>, Map<String, Any>) -> Any): Ai {
        val ai = mockk<Ai>()
        val options = slot<LlmOptions>()
        every { ai.withLlm(capture(options)) } answers {
            val runner = mockk<PromptRunner>()
            every { runner.withId(any()) } returns runner
            every { runner.creating(any<Class<Any>>()) } answers {
                val type = firstArg<Class<Any>>()
                var examples: Any? = null
                val creating = mockk<PromptRunner.Creating<Any>>()
                every { creating.withExamples(any<Iterable<CreationExample<Any>>>()) } answers { examples = firstArg(); creating }
                every { creating.fromTemplate(any(), any()) } answers {
                    val model = secondArg<Map<String, Any>>()
                    calls += Call(options.captured, type, firstArg(), model, examples)
                    answer(type, model)
                }
                creating
            }
            runner
        }
        return ai
    }

    private fun render(template: String, model: Map<String, Any>) = renderer.renderLoadedTemplate(template, model)

    @Test
    fun `DEFAULT asks exactly as before, one call with Dice's prompt and answer and nothing checked`() {
        val calls = ArrayList<Call>()
        val ungrounded = SuggestedProposition(text = "Alice lives in Berlin since 1999.", confidence = 0.8, grounding = listOf("message 1 (OTHER)"))
        val options = LlmOptions.withModel("big")
        val example = CreationExample("e", PropositionsResult(emptyList()))
        val extractor = LlmPropositionExtractor.withLlm(options).withAi(ai(calls) { _, _ -> PropositionsResult(listOf(ungrounded)) }).withExample(example)
        val chunk = Chunk.create("Alice wohnt in Berlin.", "doc")
        val ctx = context.withPromptVariables(mapOf("extra" to "x"))

        val result = extractor.extract(chunk, ctx)

        assertThat(result.chunkId).isEqualTo(chunk.id)
        assertThat(result.propositions).containsExactly(ungrounded)
        val call = calls.single()
        assertThat(call.options).isSameAs(options)
        assertThat(call.type).isEqualTo(PropositionsResult::class.java)
        assertThat(call.template).isEqualTo("dice/extract_propositions")
        assertThat(call.examples).isEqualTo(listOf(example))
        assertThat(call.model["extra"]).isEqualTo("x")
        // The prompt is the one the model of before renders, character for character.
        val before = TemplateModel(ctx, chunk, SchemaAdherence.DEFAULT, emptyList(), ExtractionPerspective.ALL)
        assertThat(render(call.template, call.model)).isEqualTo(render("dice/extract_propositions", mapOf("model" to before, "extra" to "x")))
    }

    @Test
    fun `the old constructor still builds a DEFAULT extractor`() {
        val calls = ArrayList<Call>()
        val extractor = LlmPropositionExtractor(
            LlmOptions.withModel("big"), ai(calls) { _, _ -> PropositionsResult(emptyList()) }, "custom/template",
            emptyList(), SchemaAdherence.DEFAULT, 100, null, ExtractionPerspective.ALL,
        )
        assertThat(extractor.assembly).isSameAs(ExtractionAssembly.DEFAULT)
        extractor.extract(Chunk.create("x", "doc"), context)
        assertThat(calls.single().template).isEqualTo("custom/template")
    }

    private val thread = ConversationChunks.of(
        listOf(
            Turn("Pouvez-vous m'envoyer le devis du plombier avant vendredi ?", "Claire Dubois"),
            Turn("Martin Leroy propose 1 240 € pour la chaudière et peut commencer le 12 janvier.", "Marc"),
            Turn("Parfait, réservons-le.", "Claire Dubois"),
        ),
        "thread",
    )

    private fun answerFrench(type: Class<*>, model: Map<String, Any>): Any {
        assertThat(type).isEqualTo(CompactPropositionsResult::class.java)
        val unit = (model["model"] as TemplateModel).unit!!
        return CompactPropositionsResult(
            when (unit.index) {
                0 -> listOf(CompactProposition("envoyer le devis du plombier avant vendredi", "Claire Dubois demande le devis avant vendredi.", "ASKED", Certainty.FIRM))
                1 -> listOf(
                    CompactProposition("Martin Leroy propose 1 240 €", "Martin Leroy propose 1240 € pour la chaudière.", "PROPOSED", Certainty.FIRM),
                    CompactProposition("peut commencer le 12 janvier", "Martin Leroy peut commencer le 12 janvier à 9 h.", "PROPOSED", Certainty.FIRM),
                    CompactProposition("le devis du plombier", "Claire a demandé le devis.", "ASKED", Certainty.FIRM),
                )
                else -> listOf(CompactProposition("réservons-le", "Claire Dubois accepte de réserver Martin Leroy.", "AGREED", Certainty.FIRM))
            },
        )
    }

    @Test
    fun `SMALL_MODEL asks turn by turn, compactly, and checks every answer against its turn`() {
        val calls = ArrayList<Call>()
        val dropped = ArrayList<String>()
        val extractor = LlmPropositionExtractor.withLlm(LlmOptions.withModel("small")).withAi(ai(calls, ::answerFrench))
            .withAssembly(ExtractionAssembly.SMALL_MODEL)
            .withDroppedListener { p, reason, _, unit -> dropped += "${unit.index} $reason: ${p.text}" }

        val result = extractor.extract(thread, context.withPromptVariables(mapOf("language" to "French")))

        assertThat(calls).hasSize(3)
        assertThat(calls.map { it.template }.toSet()).containsExactly("dice/extract_propositions_small_model")
        assertThat(calls.first().examples).isNull()
        assertThat(calls.first().options.getNativeStructuredOutput()).isEqualTo(NativeStructuredOutputMode.ENABLED)
        assertThat(calls.first().options.maxTokens).isEqualTo(ExtractionAssembly.SMALL_MODEL_MAX_TOKENS)
        assertThat(result.chunkId).isEqualTo(thread.id)
        assertThat(result.propositions.map { it.text to it.standing }).containsExactly(
            "Claire Dubois demande le devis avant vendredi." to PropositionStanding.ASKED,
            "Martin Leroy propose 1240 € pour la chaudière." to PropositionStanding.PROPOSED,
            "Claire Dubois accepte de réserver Martin Leroy." to PropositionStanding.AGREED,
        )
        assertThat(dropped).containsExactly(
            "1 number not in source: Martin Leroy peut commencer le 12 janvier à 9 h.",
            "1 grounding not in source: Claire a demandé le devis.",
        )

        val prompt = render(calls[1].template, calls[1].model)
        assertThat(prompt).contains("one short sentence in French")
        assertThat(prompt).contains(""""earlier":[{"speaker":"Claire Dubois","text":"Pouvez-vous""")
        assertThat(prompt).contains(""""turn":{"speaker":"Marc","text":"Martin Leroy propose""")
        assertThat(prompt).doesNotContain("English")
        assertThat(prompt.length).isLessThan(2_000)
    }

    @Test
    fun `with mail's words the small-model prompt is as it was`() {
        val calls = ArrayList<Call>()
        LlmPropositionExtractor.withLlm(LlmOptions.withModel("small")).withAi(ai(calls, ::answerFrench))
            .withAssembly(ExtractionAssembly.SMALL_MODEL)
            .extract(thread, context.withPromptVariables(mapOf("language" to "French")))
        for (call in calls) {
            assertThat(render(call.template, call.model)).isEqualTo(render("before/extract_propositions_small_model", call.model))
        }
    }

    @Test
    fun `the small-model prompt asks for an application's own standing words`() {
        val calls = ArrayList<Call>()
        val medicine = StandingVocabulary.of(
            PropositionStanding("suspected", StandingStage.OPEN, "the doctor suspects it, not yet confirmed"),
            PropositionStanding("confirmed", StandingStage.SETTLED),
            PropositionStanding("ruled out", StandingStage.REJECTED, "a test or the doctor excludes it"),
        )
        LlmPropositionExtractor.withLlm(LlmOptions.withModel("small"))
            .withAi(ai(calls) { _, _ -> CompactPropositionsResult(emptyList()) })
            .withAssembly(ExtractionAssembly.smallModel(standings = medicine))
            .extract(Chunk.create("Dr. Kim: Borreliose ist ausgeschlossen.", "doc"), context)
        val prompt = render(calls.single().template, calls.single().model)
        assertThat(prompt).contains("- \"standing\": SUSPECTED, CONFIRMED or RULED_OUT.")
        assertThat(prompt).contains("  - SUSPECTED: the doctor suspects it, not yet confirmed")
        assertThat(prompt).contains("  - CONFIRMED: settled")
        assertThat(prompt).contains("  - RULED_OUT: a test or the doctor excludes it")
        assertThat(prompt).doesNotContain("ASKED", "PROPOSED", "proposes, agrees to")
    }

    @Test
    fun `a template set on the extractor wins over the assembly's`() {
        val calls = ArrayList<Call>()
        LlmPropositionExtractor.withLlm(LlmOptions.withModel("small")).withAi(ai(calls, ::answerFrench))
            .withAssembly(ExtractionAssembly.SMALL_MODEL).withTemplate("mine/compact")
            .extract(thread, context)
        assertThat(calls.map { it.template }.toSet()).containsExactly("mine/compact")
    }

    @Test
    fun `units mix with DEFAULT's format, and the checks opt in`() {
        val calls = ArrayList<Call>()
        val answer = SuggestedProposition(text = "Martin Leroy demande 1500 €.", confidence = 0.9)
        val extractor = LlmPropositionExtractor.withLlm(LlmOptions.withModel("big")).withAi(ai(calls) { _, _ -> PropositionsResult(listOf(answer)) })
            .withAssembly(ExtractionAssembly.DEFAULT.withUnits(ExtractionUnitStrategy.perTurn()).withCheck(PropositionCheck.NUMBERS_IN_SOURCE))
        val result = extractor.extract(thread, context)
        assertThat(calls).hasSize(3)
        assertThat(calls.map { it.type }.toSet()).containsExactly(PropositionsResult::class.java)
        assertThat(result.propositions).isEmpty()
    }

    @Test
    fun `a German source asked of SMALL_MODEL names the language of the text when nobody names it`() {
        val calls = ArrayList<Call>()
        LlmPropositionExtractor.withLlm(LlmOptions.withModel("small")).withAi(ai(calls) { _, _ -> CompactPropositionsResult(emptyList()) })
            .withAssembly(ExtractionAssembly.SMALL_MODEL)
            .extract(Chunk.create("Lea Brandt: Der 21. März passt mir.", "doc"), context)
        val prompt = render(calls.single().template, calls.single().model)
        assertThat(prompt).contains("one short sentence in ${OutputLanguage.SAME_AS_TEXT}")
        assertThat(prompt).contains("Der 21. März passt mir.")
    }

    @Test
    fun `an interrupted thread stops between turns`() {
        val calls = ArrayList<Call>()
        val extractor = LlmPropositionExtractor.withLlm(LlmOptions.withModel("small")).withAi(ai(calls) { _, _ ->
            Thread.currentThread().interrupt()
            CompactPropositionsResult(emptyList())
        }).withAssembly(ExtractionAssembly.SMALL_MODEL)
        assertThatThrownBy { extractor.extract(thread, context) }.isInstanceOf(InterruptedException::class.java)
        assertThat(calls).hasSize(1)
    }

    @Test
    fun `turns already extracted are shown for sense but not asked about`() {
        val calls = ArrayList<Call>()
        val turns = listOf(
            Turn("Pouvez-vous m'envoyer le devis du plombier avant vendredi ?", "Claire Dubois", id = "m1", contextOnly = true),
            Turn("Martin Leroy propose 1 240 € pour la chaudière.", "Marc", id = "m2", contextOnly = true),
            Turn("Parfait, réservons-le.", "Claire Dubois", id = "m3"),
        )
        val result = LlmPropositionExtractor.withLlm(LlmOptions.withModel("small")).withAi(ai(calls) { _, _ ->
            CompactPropositionsResult(listOf(CompactProposition("réservons-le", "Claire Dubois accepte de réserver Martin Leroy.", "AGREED", Certainty.FIRM)))
        }).withAssembly(ExtractionAssembly.SMALL_MODEL).extract(ConversationChunks.of(turns, "thread"), context)

        assertThat(calls).hasSize(1)
        val unit = (calls.single().model["model"] as TemplateModel).unit!!
        assertThat(unit.text).isEqualTo("Parfait, réservons-le.")
        assertThat(unit.earlier.map { it.text }).containsExactly(turns[0].text, turns[1].text)
        assertThat(result.propositions.single().metadata).containsExactlyInAnyOrderEntriesOf(
            mapOf(ExtractionUnit.TURN_INDEX_KEY to 2, ExtractionUnit.TURN_ID_KEY to "m3"),
        )
    }

    @Test
    fun `each kept proposition says which turn it came from, and keeps it when resolved`() {
        val calls = ArrayList<Call>()
        val extractor = LlmPropositionExtractor.withLlm(LlmOptions.withModel("small")).withAi(ai(calls, ::answerFrench))
            .withAssembly(ExtractionAssembly.SMALL_MODEL)
        val suggested = extractor.extract(thread, context)
        assertThat(suggested.propositions.map { it.metadata[ExtractionUnit.TURN_INDEX_KEY] }).containsExactly(0, 1, 2)
        assertThat(suggested.propositions.map { it.metadata.containsKey(ExtractionUnit.TURN_ID_KEY) }).containsOnly(false)

        val resolved = extractor.resolvePropositions(suggested, Resolutions<SuggestedEntityResolution>(chunkIds = setOf(thread.id), resolutions = emptyList()), context)
        assertThat(resolved.map { it.metadata[ExtractionUnit.TURN_INDEX_KEY] }).containsExactly(0, 1, 2)
        assertThat(resolved.map { it.grounding }).containsOnly(listOf(thread.id))
    }

    @Test
    fun `DEFAULT stamps no turn on what it finds`() {
        val calls = ArrayList<Call>()
        val answer = SuggestedProposition(text = "Alice wohnt in Köln.", confidence = 0.9)
        val result = LlmPropositionExtractor.withLlm(LlmOptions.withModel("big")).withAi(ai(calls) { _, _ -> PropositionsResult(listOf(answer)) })
            .extract(Chunk.create("Alice wohnt in Köln.", "doc"), context)
        assertThat(result.propositions).containsExactly(answer)
        assertThat(result.propositions.single().metadata).isEmpty()
    }

    @Test
    fun `the model cannot set a proposition's metadata`() {
        val read = diceJsonMapper().readValue(
            """{"text":"Alice wohnt in Köln.","confidence":0.9,"metadata":{"dice.turn.index":7}}""",
            SuggestedProposition::class.java,
        )
        assertThat(read.text).isEqualTo("Alice wohnt in Köln.")
        assertThat(read.metadata).isEmpty()
        assertThat(JacksonOutputConverter(PropositionsResult::class.java, diceJsonMapper()).jsonSchema).doesNotContain("metadata")
    }

    @Test
    fun `the compact format with no language named still names one`() {
        val calls = ArrayList<Call>()
        LlmPropositionExtractor.withLlm(LlmOptions.withModel("small")).withAi(ai(calls) { _, _ -> CompactPropositionsResult(emptyList()) })
            .withAssembly(ExtractionAssembly.DEFAULT.withFormat(ExtractionFormat.compact()))
            .extract(Chunk.create("Der 21. März passt mir.", "doc"), context)
        val prompt = render(calls.single().template, calls.single().model)
        assertThat(prompt).contains("one short sentence in ${OutputLanguage.SAME_AS_TEXT},")
    }

    @Test
    fun `a chunk whose turns are all context only asks nothing and finds nothing`() {
        val calls = ArrayList<Call>()
        val chunk = ConversationChunks.of(listOf(Turn("Schon besprochen.", "Lea", contextOnly = true)), "thread")
        val result = LlmPropositionExtractor.withLlm(LlmOptions.withModel("small")).withAi(ai(calls) { _, _ -> error("not asked") })
            .withAssembly(ExtractionAssembly.SMALL_MODEL).extract(chunk, context)
        assertThat(calls).isEmpty()
        assertThat(result.chunkId).isEqualTo(chunk.id)
        assertThat(result.propositions).isEmpty()
    }

    @Test
    fun `a turn whose answer fails loses only that turn's propositions`() {
        val calls = ArrayList<Call>()
        val extractor = LlmPropositionExtractor.withLlm(LlmOptions.withModel("small")).withAi(ai(calls) { type, model ->
            if ((model["model"] as TemplateModel).unit!!.index == 1) throw IllegalStateException("could not read the answer")
            answerFrench(type, model)
        }).withAssembly(ExtractionAssembly.SMALL_MODEL)

        val result = extractor.extract(thread, context)

        assertThat(calls).hasSize(3)
        assertThat(result.propositions.map { it.metadata[ExtractionUnit.TURN_INDEX_KEY] }).containsExactly(0, 2)
    }

    @Test
    fun `a chunk whose every answer fails fails, as a whole chunk always has`() {
        val calls = ArrayList<Call>()
        val failing = ai(calls) { _, _ -> throw IllegalStateException("could not read the answer") }
        assertThatThrownBy {
            LlmPropositionExtractor.withLlm(LlmOptions.withModel("small")).withAi(failing).withAssembly(ExtractionAssembly.SMALL_MODEL).extract(thread, context)
        }.isInstanceOf(IllegalStateException::class.java)
        assertThat(calls).hasSize(3)
        assertThatThrownBy {
            LlmPropositionExtractor.withLlm(LlmOptions.withModel("big")).withAi(failing).extract(Chunk.create("x", "doc"), context)
        }.isInstanceOf(IllegalStateException::class.java)
    }
}
