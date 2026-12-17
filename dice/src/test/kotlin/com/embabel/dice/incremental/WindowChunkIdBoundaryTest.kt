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
package com.embabel.dice.incremental

import com.embabel.agent.api.common.Ai
import com.embabel.agent.api.common.CreationExample
import com.embabel.agent.api.common.PromptRunner
import com.embabel.agent.core.ContextId
import com.embabel.agent.core.DataDictionary
import com.embabel.agent.rag.model.Chunk
import com.embabel.agent.rag.service.support.InMemoryNamedEntityDataRepository
import com.embabel.chat.Message
import com.embabel.chat.UserMessage
import com.embabel.common.ai.model.LlmOptions
import com.embabel.dice.common.SourceAnalysisContext
import com.embabel.dice.common.resolver.AlwaysCreateEntityResolver
import com.embabel.dice.incremental.proposition.PropositionIncrementalAnalyzer
import com.embabel.dice.pipeline.ChunkPropositionResult
import com.embabel.dice.pipeline.PropositionPipeline
import com.embabel.dice.proposition.SuggestedProposition
import com.embabel.dice.proposition.extraction.LlmPropositionExtractor
import com.embabel.dice.proposition.extraction.PropositionsResult
import com.embabel.dice.proposition.extraction.TemplateModel
import com.embabel.dice.proposition.revision.LlmPropositionReviser
import com.embabel.dice.proposition.store.InMemoryPropositionRepository
import com.embabel.dice.text2graph.builder.Person
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/*
 * The window chunk id must notice when an edit moves text from one message into its neighbour.
 * Moving the text across a boundary can leave the window text and the item ids exactly as they
 * were. A fact the model names no item for is grounded on the chunk id, so if the chunk id stayed
 * the same, new evidence would look like a replay of the old window.
 */
class WindowChunkIdBoundaryTest {

    private val schema = DataDictionary.fromClasses("window-chunk-id-boundary", Person::class.java)

    private val context = SourceAnalysisContext(
        schema = schema,
        entityResolver = AlwaysCreateEntityResolver,
        contextId = ContextId("window-chunk-id-boundary"),
    )

    /**
     * A source whose messages can be swapped out between calls. Item ids come from the position,
     * so an edited message keeps its id.
     */
    private class ListSource(
        override val id: String,
        var items: List<Message>,
    ) : IncrementalSource<Message> {
        override val size: Int get() = items.size
        override fun getItems(start: Int, end: Int): List<Message> = items.subList(start, end).toList()
    }

    /**
     * Uses the default message formatter and window settings, and keeps every window it analyses.
     */
    private class RecordingAnalyzer(store: ChunkHistoryStore) : AbstractIncrementalAnalyzer<Message, Chunk>(
        historyStore = store,
        formatter = MessageFormatter.INSTANCE,
        config = WindowConfig(),
    ) {
        val chunks = mutableListOf<Chunk>()

        override fun processChunk(chunk: Chunk, context: SourceAnalysisContext): Chunk {
            chunks += chunk
            return chunk
        }
    }

    private fun users(vararg bodies: String): List<Message> = bodies.map { UserMessage(it) }

    // This is what the window puts between message 1 and message 2, so a body that contains it
    // reads exactly like a message boundary.
    private val boundary = "\n\n--- item 2 ---\nUser: "

    private val alice = "Alice works at Acme"

    /** The confidence the stubbed model gives the fact. */
    private val modelConfidence = 0.6

    /** The confidence an identical restatement lifts a stored fact to: 0.6 + 0.6 * 0.3. */
    private val reinforcedConfidence = 0.78

    private val before = arrayOf("$alice${boundary}B", "C")
    private val after = arrayOf(alice, "B${boundary}C")

    @Test
    fun `an edit that moves text across a message boundary gets a new chunk id`() {
        val analyzer = RecordingAnalyzer(InMemoryChunkHistoryStore())
        val source = ListSource("conversation", users(*before))
        assertNotNull(analyzer.analyzeNow(source, context))

        source.items = users(*after)
        assertNotNull(analyzer.analyzeNow(source, context))

        val (first, second) = analyzer.chunks
        // The setup only proves something if the two windows really look the same apart from
        // where the messages start and end.
        assertEquals(first.text, second.text)
        assertNotEquals(first.chunkItemIds(), emptyList<String>())
        assertEquals(first.chunkItemIds(), second.chunkItemIds())
        assertNotEquals(first.id, second.id, "the moved boundary kept the old chunk id")
    }

    @Test
    fun `the same messages keep their chunk id and are still skipped`() {
        val analyzer = RecordingAnalyzer(InMemoryChunkHistoryStore())
        val source = ListSource("conversation", users(*before))
        assertNotNull(analyzer.analyzeNow(source, context))

        source.items = users(*before)
        assertNull(analyzer.analyzeNow(source, context))
        assertEquals(1, analyzer.chunks.size)

        // A fresh history, as after a lost record, reads the same window again under the same id.
        val fresh = RecordingAnalyzer(InMemoryChunkHistoryStore())
        assertNotNull(fresh.analyzeNow(ListSource("conversation", users(*before)), context))
        assertEquals(analyzer.chunks.single().id, fresh.chunks.single().id)
    }

    @Test
    fun `a fact with no item label from the edited window counts as new evidence`() {
        val pipeline = Pipeline()
        val source = ListSource("conversation", users(*before))
        pipeline.window(source)
        assertEquals(modelConfidence, pipeline.stored().confidence, 1e-9)

        source.items = users(*after)
        val edited = pipeline.window(source)

        assertEquals(0, edited.replayedCount, "the edited window was treated as a replay")
        val stored = pipeline.stored()
        assertEquals(2, stored.provenanceEntries.size, "entries: ${stored.provenanceEntries}")
        assertEquals(reinforcedConfidence, stored.confidence, 1e-9)
    }

    @Test
    fun `a fact with no item label from the same window read again is a replay`() {
        val pipeline = Pipeline()
        pipeline.window(ListSource("conversation", users(*before)))
        val first = pipeline.stored()

        // A fresh history store reads the window again, as after a record that never landed.
        val again = pipeline.window(ListSource("conversation", users(*before)), InMemoryChunkHistoryStore())

        assertTrue(again.revisionResults.single().isReplay, "a replay: ${again.revisionResults}")
        assertEquals(first, pipeline.stored())
        assertEquals(modelConfidence, pipeline.stored().confidence, 1e-9)
    }

    private fun Chunk.chunkItemIds(): List<String> = WindowItems.of(this).map { it.itemId }

    /**
     * The real extractor, revision and in-memory store, over a model stub that states [alice] with
     * no item label whenever the window mentions Acme.
     */
    private inner class Pipeline {
        val repository = InMemoryPropositionRepository()
        private val entities = InMemoryNamedEntityDataRepository(schema)
        private val historyStore = InMemoryChunkHistoryStore()

        private val pipeline = PropositionPipeline
            .withExtractor(extractor())
            .withRevision(LlmPropositionReviser(llmOptions = mockk(), ai = mockk()), repository)

        /** Analyses the window of [source] with the default window settings and saves the result. */
        fun window(source: ListSource, store: ChunkHistoryStore = historyStore): ChunkPropositionResult {
            val analyzer = PropositionIncrementalAnalyzer(pipeline, store, MessageFormatter.INSTANCE)
            val result = analyzer.analyzeNow(source, context)!!
            result.persist(repository, entities)
            return result
        }

        fun stored() = repository.findAll().single { it.text == alice }

        private fun extractor(): LlmPropositionExtractor {
            val ai = mockk<Ai>()
            val runner = mockk<PromptRunner>()
            val creating = mockk<PromptRunner.Creating<PropositionsResult>>()
            every { ai.withLlm(any<LlmOptions>()) } returns runner
            every { runner.withId(any()) } returns runner
            every { runner.creating(PropositionsResult::class.java) } returns creating
            every { creating.withExamples(any<Iterable<CreationExample<PropositionsResult>>>()) } returns creating
            every { creating.fromTemplate(any(), any()) } answers {
                val chunk = (secondArg<Map<String, Any>>()["model"] as TemplateModel).chunk
                PropositionsResult(
                    if ("Acme" in chunk.text) {
                        listOf(SuggestedProposition(text = alice, confidence = modelConfidence, grounding = emptyList()))
                    } else {
                        emptyList()
                    }
                )
            }
            return LlmPropositionExtractor.withLlm(LlmOptions()).withAi(ai)
        }
    }
}
