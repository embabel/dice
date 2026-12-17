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
package com.embabel.dice.proposition.extraction

import com.embabel.agent.api.common.Ai
import com.embabel.agent.api.common.CreationExample
import com.embabel.agent.api.common.PromptRunner
import com.embabel.agent.core.ContextId
import com.embabel.agent.core.DataDictionary
import com.embabel.agent.rag.model.Chunk
import com.embabel.common.ai.model.LlmOptions
import com.embabel.common.textio.template.JinjaProperties
import com.embabel.common.textio.template.JinjavaTemplateRenderer
import com.embabel.dice.common.Resolutions
import com.embabel.dice.common.SourceAnalysisContext
import com.embabel.dice.common.SuggestedEntityResolution
import com.embabel.dice.common.resolver.AlwaysCreateEntityResolver
import com.embabel.dice.incremental.WindowItem
import com.embabel.dice.incremental.WindowItems
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.PropositionExtractor
import com.embabel.dice.proposition.SuggestedProposition
import com.embabel.dice.proposition.SuggestedPropositions
import com.embabel.dice.proposition.store.InMemoryPropositionRepository
import io.mockk.CapturingSlot
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.core.io.DefaultResourceLoader
import java.nio.file.Files
import java.nio.file.Path

/**
 * Grounding of extracted statements on the window items the model names, through the real
 * [LlmPropositionExtractor.extract] and [LlmPropositionExtractor.resolvePropositions] with a
 * stubbed model.
 */
class LlmPropositionExtractorGroundingTest {

    private val context = SourceAnalysisContext(
        schema = DataDictionary.fromClasses("test"),
        entityResolver = AlwaysCreateEntityResolver,
        contextId = ContextId("ctx"),
    )

    /** Grounding ids of the items `src#0` to `src#<count - 1>`, in window order. */
    private fun itemIds(count: Int): List<String> =
        (0 until count).map { WindowItems.groundingId("ctx", "src", "src#$it") }

    /** A window chunk with [count] labelled items whose metadata spans fit its text. */
    private fun labelledChunk(count: Int): Chunk = labelledChunk((0 until count).map { "Message number $it." })

    /** A window chunk with one labelled item per entry of [bodies]. */
    private fun labelledChunk(bodies: List<String>): Chunk {
        val count = bodies.size
        val ids = itemIds(count)
        val text = StringBuilder()
        val entries = (0 until count).map { i ->
            // Shaped like the analyzer's windows: a blank line between items, and the span
            // starts after the label line.
            if (i > 0) text.append("\n\n")
            text.append("--- item ${i + 1} ---\n")
            val start = text.length
            text.append(bodies[i])
            mapOf("id" to ids[i], "itemId" to "src#$i", "start" to start, "end" to text.length)
        }
        // The chunk id is derived from the items the way the analyzer derives it, since a window
        // whose id does not match its items is not trusted.
        val items = entries.map { WindowItem(it["id"] as String, it["itemId"] as String, it["start"] as Int, it["end"] as Int) }
        val chunk = Chunk.create(
            text = text.toString(),
            parentId = "src",
            id = WindowItems.windowChunkId("ctx", "src", 0, count, WindowItems.windowKey(items, text.toString())),
            metadata = mapOf(
                "source_id" to "src",
                "start_index" to 0,
                "end_index" to count,
                WindowItems.METADATA_KEY to entries,
            ),
        )
        assertEquals(count, WindowItems.of(chunk, "ctx").size, "fixture must be a valid window")
        return chunk
    }

    private class Stub(val extractor: LlmPropositionExtractor, val model: CapturingSlot<Map<String, Any>>)

    /** A real extractor whose model call answers with [statements] and records the template model. */
    private fun stub(
        statements: List<SuggestedProposition>,
        repository: InMemoryPropositionRepository? = null,
    ): Stub {
        val ai = mockk<Ai>()
        val runner = mockk<PromptRunner>()
        val creating = mockk<PromptRunner.Creating<PropositionsResult>>()
        val model = slot<Map<String, Any>>()
        every { ai.withLlm(any<LlmOptions>()) } returns runner
        every { runner.withId(any()) } returns runner
        every { runner.creating(PropositionsResult::class.java) } returns creating
        every { creating.withExamples(any<Iterable<CreationExample<PropositionsResult>>>()) } returns creating
        every { creating.fromTemplate(any(), capture(model)) } returns PropositionsResult(statements)
        var extractor = LlmPropositionExtractor.withLlm(LlmOptions()).withAi(ai)
        if (repository != null) extractor = extractor.withPropositionRepository(repository)
        return Stub(extractor, model)
    }

    private fun statement(text: String, grounding: List<String>) =
        SuggestedProposition(text = text, confidence = 0.9, grounding = grounding)

    /** Runs [chunk] through `extract` then `resolvePropositions` and returns each grounding. */
    private fun groundings(chunk: Chunk, vararg grounding: List<String>): List<List<String>> {
        val stub = stub(grounding.mapIndexed { i, g -> statement("Fact $i", g) })
        return resolve(stub.extractor, chunk).map { it.grounding }
    }

    private fun resolve(
        extractor: LlmPropositionExtractor,
        chunk: Chunk,
        context: SourceAnalysisContext = this.context,
    ): List<Proposition> {
        val suggested = extractor.extract(chunk, context)
        return extractor.resolvePropositions(suggested, Resolutions(setOf(chunk.id), emptyList<SuggestedEntityResolution>()), context)
    }

    @Test
    fun `E1 trims, collapses duplicates and keeps first seen order without the chunk id`() {
        val chunk = labelledChunk(2)
        val ids = itemIds(2)

        assertEquals(listOf(listOf(ids[1], ids[0])), groundings(chunk, listOf(" 2 ", "1", "2")))
    }

    @Test
    fun `E2 keeps only exact label numbers`() {
        val chunk = labelledChunk(3)
        val ids = itemIds(3)
        val values = listOf("2", "0", "4", "-1", "01", "+1", "1.0", "１", "٢", "x", "", ids[0])

        assertEquals(listOf(listOf(ids[1])), groundings(chunk, values))
    }

    @Test
    fun `E2 trim removes surrounding whitespace before matching`() {
        val chunk = labelledChunk(3)
        val ids = itemIds(3)

        assertEquals(listOf(listOf(ids[1], ids[2])), groundings(chunk, listOf("2\n", " 3")))
    }

    @Test
    fun `E3 labelled chunk with no valid number or an empty grounding falls back to the chunk id`() {
        val chunk = labelledChunk(2)

        assertEquals(
            listOf(listOf(chunk.id), listOf(chunk.id)),
            groundings(chunk, listOf("0", "3", "x"), emptyList()),
        )
    }

    // Jackson can put nulls into a Kotlin List<String>, so these use an unchecked cast.
    @Suppress("UNCHECKED_CAST")
    private fun withNulls(vararg values: String?): List<String> = listOf(*values) as List<String>

    @Test
    fun `E8 a null value in grounding is skipped`() {
        val chunk = labelledChunk(2)
        val ids = itemIds(2)

        assertEquals(listOf(listOf(ids[1])), groundings(chunk, withNulls(null, "2")))
    }

    @Test
    fun `E9 a grounding list of only nulls falls back like an empty one`() {
        val chunk = labelledChunk(2)

        assertEquals(
            groundings(chunk, emptyList()),
            groundings(chunk, withNulls(null)),
        )
        assertEquals(listOf(listOf(chunk.id)), groundings(chunk, withNulls(null)))
    }

    @Test
    fun `E4 ordinary chunk ignores the model grounding`() {
        val chunk = Chunk.create(text = "Alice joined Acme Corp.", parentId = "src")
        val stub = stub(listOf(statement("Alice works at Acme Corp", listOf("1"))))

        val suggested = stub.extractor.extract(chunk, context)
        assertEquals(emptyList<String>(), suggested.propositions.single().grounding)
        assertEquals(false, stub.model.captured["labelledWindow"])

        val propositions = stub.extractor.resolvePropositions(
            suggested,
            Resolutions(setOf(chunk.id), emptyList<SuggestedEntityResolution>()),
            context,
        )
        assertEquals(listOf(chunk.id), propositions.single().grounding)
    }

    @Test
    fun `caller prompt variables cannot turn the labelled window flag off`() {
        val stub = stub(listOf(statement("Alice works at Acme Corp", listOf("1"))))

        stub.extractor.extract(
            labelledChunk(2),
            context.withPromptVariables(mapOf("labelledWindow" to false)),
        )

        assertEquals(true, stub.model.captured["labelledWindow"])
    }

    @Test
    fun `caller prompt variables cannot turn the labelled window flag on`() {
        val stub = stub(listOf(statement("Alice works at Acme Corp", listOf("1"))))

        stub.extractor.extract(
            Chunk.create(text = "Alice joined Acme Corp.", parentId = "src"),
            context.withPromptVariables(mapOf("labelledWindow" to true)),
        )

        assertEquals(false, stub.model.captured["labelledWindow"])
    }

    private fun render(template: String, model: Map<String, Any>): String = JinjavaTemplateRenderer(
        jinja = JinjaProperties(prefix = "classpath:/prompts/", suffix = ".jinja"),
        resourceLoader = DefaultResourceLoader(),
    ).renderLoadedTemplate(template, model)

    /** Writes a custom template to [dir] and returns the name the extractor loads it by. */
    private fun customTemplate(dir: Path, body: String): String {
        val file = dir.resolve("custom.jinja")
        Files.writeString(file, body)
        return file.toUri().toString()
    }

    @Test
    fun `caller prompt variables cannot replace the model on a labelled window`() {
        val chunk = labelledChunk(2)
        val ids = itemIds(2)
        val carol = Chunk.create(text = "Carol joined Initech.", parentId = "other")
        val stub = stub(listOf(statement("Alice works at Acme Corp", listOf("1"))))
        val callerModel = TemplateModel(
            context = context,
            chunk = carol,
            schemaAdherence = stub.extractor.schemaAdherence,
            existingPropositions = emptyList(),
        )

        val propositions = resolve(stub.extractor, chunk, context.withPromptVariables(mapOf("model" to callerModel)))

        val sent = stub.model.captured["model"] as TemplateModel
        assertEquals(chunk, sent.chunk)
        val prompt = render("dice/extract_propositions", stub.model.captured)
        assertTrue(prompt.contains("Message number 1."), prompt)
        assertFalse(prompt.contains("Carol"), prompt)
        assertEquals(listOf(ids[0]), propositions.single().grounding)
    }

    @Test
    fun `a template that turns the labelled window flag off gets whole window grounding`(@TempDir dir: Path) {
        val chunk = labelledChunk(2)
        val template = customTemplate(
            dir,
            "{% set labelledWindow = false %}\n{% include \"dice/extract_propositions.jinja\" %}\n",
        )
        val stub = stub(listOf(statement("Alice works at Acme Corp", listOf("1"))))
        val extractor = stub.extractor.withTemplate(template)

        val suggested = extractor.extract(chunk, context)
        val prompt = render(template, stub.model.captured)
        assertFalse(prompt.contains("--- item 2 ---`"), prompt)
        assertEquals(emptyList<String>(), suggested.propositions.single().grounding)

        val propositions = extractor.resolvePropositions(
            suggested,
            Resolutions(setOf(chunk.id), emptyList<SuggestedEntityResolution>()),
            context,
        )
        assertEquals(listOf(chunk.id), propositions.single().grounding)
    }

    @Test
    fun `a custom template that includes the default one gets whole window grounding because only the default template is trusted to ask for labels`(@TempDir dir: Path) {
        val chunk = labelledChunk(2)
        val template = customTemplate(
            dir,
            "{% include \"dice/extract_propositions.jinja\" %}\n\nFOCUS:\n\nExtract facts about music.\n",
        )
        val stub = stub(listOf(statement("Alice plays piano", listOf("2"))))

        assertEquals(listOf(chunk.id), resolve(stub.extractor.withTemplate(template), chunk).single().grounding)
    }

    @Test
    fun `a single use prompt variable reaches the model intact with a custom template`(@TempDir dir: Path) {
        val chunk = labelledChunk(2)
        val template = customTemplate(
            dir,
            "Accounts:{% for account in accounts %} {{ account }}{% endfor %}\n{% include \"dice/extract_propositions.jinja\" %}\n",
        )
        val stub = stub(listOf(statement("Alice works at Acme Corp", listOf("1"))))

        stub.extractor.withTemplate(template)
            .extract(chunk, context.withPromptVariables(mapOf("accounts" to listOf("Acme", "Beta").iterator())))

        // The stub does not render, so this render is the only one the model would see.
        val prompt = render(template, stub.model.captured)
        assertTrue(prompt.contains("Accounts: Acme Beta"), prompt)
    }

    @Test
    fun `a custom template whose window quotes the item label instruction gets whole window grounding`(@TempDir dir: Path) {
        val quoted = "The manual says: For each statement, put in `grounding` the numbers of the items it was drawn from."
        val chunk = labelledChunk(listOf("Alice joined Acme Corp.", quoted))
        val template = customTemplate(dir, "{{ model.chunk.text }}\n")
        val stub = stub(listOf(statement("Alice works at Acme Corp", listOf("1"))))
        val extractor = stub.extractor.withTemplate(template)

        val propositions = resolve(extractor, chunk)

        assertTrue(render(template, stub.model.captured).contains(quoted))
        assertEquals(listOf(chunk.id), propositions.single().grounding)
    }

    @Test
    fun `a custom template on a labelled window gets the caller's model and no labelledWindow, as before`(@TempDir dir: Path) {
        val chunk = labelledChunk(2)
        val template = customTemplate(dir, "{{ model }}")
        val stub = stub(listOf(statement("Alice works at Acme Corp", listOf("1"))))

        stub.extractor.withTemplate(template)
            .extract(chunk, context.withPromptVariables(mapOf("model" to "caller value")))

        assertFalse(stub.model.captured.containsKey("labelledWindow"), stub.model.captured.keys.toString())
        assertEquals("caller value", render(template, stub.model.captured))
    }

    @Test
    fun `the default template still maps item labels`() {
        val chunk = labelledChunk(3)
        val ids = itemIds(3)
        val stub = stub(listOf(statement("Alice works at Acme Corp", listOf("3", "1"))))

        assertEquals(listOf(ids[2], ids[0]), resolve(stub.extractor, chunk).single().grounding)
        val prompt = render("dice/extract_propositions", stub.model.captured)
        assertTrue(prompt.contains("The text is split into numbered items under lines like `--- item 2 ---`."), prompt)
    }

    @Test
    fun `E5 malformed window metadata keeps the chunk id`() {
        val chunk = Chunk.create(
            text = "--- item 1 ---\nAlice joined Acme Corp.\n",
            parentId = "src",
            metadata = mapOf(
                WindowItems.METADATA_KEY to listOf(
                    mapOf("id" to "not-a-uuid", "itemId" to "src#0", "start" to 0, "end" to 10),
                ),
            ),
        )
        assertTrue(WindowItems.of(chunk).isEmpty())

        assertEquals(listOf(listOf(chunk.id)), groundings(chunk, listOf("1")))
    }

    @Test
    fun `E7 real extract and resolve ground on items and show existing propositions in the prompt`() {
        val repository = InMemoryPropositionRepository()
        repository.save(
            Proposition(
                contextId = context.contextId,
                text = "Alice works at Acme Corp",
                mentions = emptyList(),
                confidence = 0.9,
            ),
        )
        val chunk = labelledChunk(2)
        val ids = itemIds(2)
        val stub = stub(
            listOf(statement("Alice works at Acme Corp", listOf("2")), statement("Bob met Alice", emptyList())),
            repository,
        )

        val propositions = resolve(stub.extractor, chunk)

        assertEquals(listOf(ids[1]), propositions[0].grounding)
        assertEquals(listOf(chunk.id), propositions[1].grounding)

        val prompt = JinjavaTemplateRenderer(
            jinja = JinjaProperties(prefix = "classpath:/prompts/", suffix = ".jinja"),
            resourceLoader = DefaultResourceLoader(),
        ).renderLoadedTemplate("dice/extract_propositions", stub.model.captured)
        assertTrue(prompt.contains("    - Alice works at Acme Corp"), prompt)
        assertTrue(prompt.contains("The text is split into numbered items under lines like `--- item 2 ---`."), prompt)
        assertTrue(prompt.contains(chunk.text.lines().first()), prompt)
    }

    /** Resolves hand-built suggestions for [chunkId] directly, the way a separate caller would. */
    private fun resolveOnly(chunkId: String, grounding: List<String>): List<String> {
        val stub = stub(emptyList())
        val suggested = SuggestedPropositions(chunkId, listOf(statement("Fact", grounding)))
        return stub.extractor.resolvePropositions(
            suggested,
            Resolutions(setOf(chunkId), emptyList<SuggestedEntityResolution>()),
            context,
        ).single().grounding
    }

    @Test
    fun `R1 a loose UUID such as 1-2-3-4-5 gets the chunk id`() {
        val chunk = Chunk.create(text = "Alice joined Acme Corp.", parentId = "src")

        assertEquals(listOf(chunk.id), resolveOnly(chunk.id, listOf("1-2-3-4-5")))
    }

    @Test
    fun `R2 the labelled path still grounds on this window's item ids`() {
        val chunk = labelledChunk(3)
        val ids = itemIds(3)

        assertEquals(listOf(listOf(ids[2]), listOf(ids[0], ids[1])), groundings(chunk, listOf("3"), listOf("1", "2")))
    }

    private val otherContext = SourceAnalysisContext(
        schema = DataDictionary.fromClasses("test"),
        entityResolver = AlwaysCreateEntityResolver,
        contextId = ContextId("other"),
    )

    @Test
    fun `R3 suggestions extracted in one context and resolved in another get the whole chunk grounding`() {
        val chunk = labelledChunk(2)
        val stub = stub(listOf(statement("Alice works at Acme Corp", listOf("1"))))

        val suggested = stub.extractor.extract(chunk, context)
        assertEquals(listOf(itemIds(2)[0]), suggested.propositions.single().grounding)
        val propositions = stub.extractor.resolvePropositions(
            suggested,
            Resolutions(setOf(chunk.id), emptyList<SuggestedEntityResolution>()),
            otherContext,
        )

        assertEquals(listOf(chunk.id), propositions.single().grounding)
    }

    @Test
    fun `R4 item ids this extractor did not map itself get the chunk id`() {
        val chunk = labelledChunk(2)
        val ids = itemIds(2)

        // The right ids for this very window, but written by hand rather than mapped by extract.
        assertEquals(listOf(chunk.id), resolveOnly(chunk.id, listOf(ids[0])))
        assertEquals(listOf(chunk.id), resolveOnly(chunk.id, listOf(ids[0], ids[1])))
    }

    @Test
    fun `R5 a delegating extractor's own UUID grounding on an ordinary chunk gets the chunk id, as on main`() {
        val chunk = Chunk.create(text = "Alice joined Acme Corp.", parentId = "src", id = "document-7")
        val llm = stub(emptyList()).extractor
        val delegating = object : PropositionExtractor by llm {
            override fun extract(chunk: Chunk, context: SourceAnalysisContext) = SuggestedPropositions(
                chunk.id,
                listOf(statement("Alice works at Acme Corp", listOf("550e8400-e29b-41d4-a716-446655440000"))),
            )
        }

        val suggested = delegating.extract(chunk, context)
        val propositions = delegating.resolvePropositions(
            suggested,
            Resolutions(setOf(chunk.id), emptyList<SuggestedEntityResolution>()),
            context,
        )

        assertEquals(listOf("document-7"), propositions.single().grounding)
    }

    @Test
    fun `R6 a copy of a mapped suggestion with other mentions keeps its item ids`() {
        // The pipeline copies a suggestion when it drops a mention, so the copy must still count as mapped.
        val chunk = labelledChunk(2)
        val stub = stub(listOf(statement("Alice works at Acme Corp", listOf("2"))))

        val suggested = stub.extractor.extract(chunk, context)
        val copied = suggested.copy(propositions = suggested.propositions.map { it.copy(mentions = emptyList(), confidence = 0.5) })
        val propositions = stub.extractor.resolvePropositions(
            copied,
            Resolutions(setOf(chunk.id), emptyList<SuggestedEntityResolution>()),
            context,
        )

        assertEquals(listOf(itemIds(2)[1]), propositions.single().grounding)
    }

    @Test
    fun `R7 calls from many threads each keep only their own window's item ids`() {
        val stub = stub(listOf(statement("Alice works at Acme Corp", listOf("1"))))
        val contexts = listOf(context, otherContext)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(8)
        try {
            val results = (0 until 200).map { n ->
                pool.submit<Boolean> {
                    val chunk = labelledChunk(2)
                    val extractIn = contexts[n % 2]
                    val resolveIn = contexts[(n / 2) % 2]
                    val suggested = stub.extractor.extract(chunk, extractIn)
                    val grounding = stub.extractor.resolvePropositions(
                        suggested,
                        Resolutions(setOf(chunk.id), emptyList<SuggestedEntityResolution>()),
                        resolveIn,
                    ).single().grounding
                    // The window only has items in "ctx", so only extract and resolve both there keep item ids.
                    val expected = if (extractIn === context && resolveIn === context) listOf(itemIds(2)[0])
                    else listOf(chunk.id)
                    grounding == expected
                }
            }.map { it.get() }
            assertTrue(results.all { it }, "mismatches: ${results.count { !it }}")
        } finally {
            pool.shutdownNow()
        }
    }
}
