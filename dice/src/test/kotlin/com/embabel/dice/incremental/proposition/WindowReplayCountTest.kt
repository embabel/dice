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
package com.embabel.dice.incremental.proposition

import com.embabel.agent.api.common.Ai
import com.embabel.agent.api.common.CreationExample
import com.embabel.agent.api.common.PromptRunner
import com.embabel.agent.core.ContextId
import com.embabel.agent.core.DataDictionary
import com.embabel.agent.rag.model.Chunk
import com.embabel.agent.rag.service.support.InMemoryNamedEntityDataRepository
import com.embabel.common.ai.model.LlmOptions
import com.embabel.dice.common.DiceEvent
import com.embabel.dice.common.PropositionMerged
import com.embabel.dice.common.PropositionReinforced
import com.embabel.dice.common.SourceAnalysisContext
import com.embabel.dice.common.resolver.AlwaysCreateEntityResolver
import com.embabel.dice.incremental.AnalysisBookmark
import com.embabel.dice.incremental.BookmarkKey
import com.embabel.dice.incremental.ChunkHistoryStore
import com.embabel.dice.incremental.InMemoryChunkHistoryStore
import com.embabel.dice.incremental.IncrementalSource
import com.embabel.dice.incremental.IncrementalSourceFormatter
import com.embabel.dice.incremental.WindowConfig
import com.embabel.dice.pipeline.ChunkPropositionResult
import com.embabel.dice.pipeline.PropositionPipeline
import com.embabel.dice.proposition.Proposition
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
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * A fact counts once per batch of new messages, however many times a window reads that batch.
 *
 * Each test runs real incremental windows through the real [LlmPropositionExtractor] with a stubbed
 * model, then revision and a save into an in-memory store. The stubbed model states a fact when its
 * key word is in the text it was asked to extract from, and ignores anything it was only shown as
 * context. A new fact starts with a reinforce count of 0, so a fact counted twice has a count of 1.
 */
class WindowReplayCountTest {

    private val schema = DataDictionary.fromClasses("window-replay", Person::class.java)
    private val alice = "Alice works at Acme"
    private val carol = "Carol lives in Paris"

    /** One conversation read in windows, with everything the stubbed model was shown. */
    private inner class Conversation(
        overlapSize: Int = 1,
        windowSize: Int = 4,
        triggerInterval: Int = 1,
        sourceId: String = "conv",
        val repository: InMemoryPropositionRepository = InMemoryPropositionRepository(),
        val historyStore: ChunkHistoryStore = InMemoryChunkHistoryStore(),
    ) {
        val messages = mutableListOf<String>()
        val events = mutableListOf<DiceEvent>()
        val shown = mutableListOf<TemplateModel>()
        private val entities = InMemoryNamedEntityDataRepository(schema)

        /** Facts the model states, by key word. */
        var facts: List<Pair<String, String>> = listOf("Acme" to alice, "Paris" to carol)

        val context = SourceAnalysisContext(
            schema = schema,
            entityResolver = AlwaysCreateEntityResolver,
            contextId = ContextId("window-replay"),
        )

        private val source = object : IncrementalSource<String> {
            override val id: String = sourceId
            override val size: Int get() = messages.size
            override fun getItems(start: Int, end: Int): List<String> = messages.subList(start, end).toList()
        }

        private val analyzer = PropositionIncrementalAnalyzer(
            pipeline = PropositionPipeline
                .withExtractor(extractor())
                .withRevision(LlmPropositionReviser(llmOptions = mockk(), ai = mockk()), repository)
                .withEventListener { events.add(it) },
            historyStore = historyStore,
            formatter = object : IncrementalSourceFormatter<String> {
                override fun format(items: List<String>): String = items.joinToString("\n")
            },
            config = WindowConfig(windowSize = windowSize, overlapSize = overlapSize, triggerInterval = triggerInterval),
        )

        private fun extractor(): LlmPropositionExtractor {
            val ai = mockk<Ai>()
            val runner = mockk<PromptRunner>()
            val creating = mockk<PromptRunner.Creating<PropositionsResult>>()
            every { ai.withLlm(any<LlmOptions>()) } returns runner
            every { runner.withId(any()) } returns runner
            every { runner.creating(PropositionsResult::class.java) } returns creating
            every { creating.withExamples(any<Iterable<CreationExample<PropositionsResult>>>()) } returns creating
            every { creating.fromTemplate(any(), any()) } answers {
                val model = secondArg<Map<String, Any>>()["model"] as TemplateModel
                shown += model
                PropositionsResult(
                    facts.filter { (key, _) -> key in model.chunk.text }
                        .map { (_, text) -> SuggestedProposition(text = text, confidence = 0.6) }
                )
            }
            return LlmPropositionExtractor.withLlm(LlmOptions()).withAi(ai)
        }

        /** Analyses the next window, saves it and records it. Null when no window was due. */
        fun window(): ChunkPropositionResult? =
            analyzer.analyzeThenRecord(source, context) { it.persist(repository, entities) }

        /** Runs windows until every message is recorded. */
        fun drain() {
            while (window() != null) Unit
        }

        /** Analyses the next window and saves it, then fails so the window is not recorded. */
        fun windowSavedThenCrashed() {
            assertThrows(IllegalStateException::class.java) {
                analyzer.analyzeThenRecord(source, context) {
                    it.persist(repository, entities)
                    throw IllegalStateException("crashed after the save")
                }
            }
        }

        fun bookmark(): Int? = historyStore.getLastBookmark(BookmarkKey(context.contextId, source.id))?.endIndex

        fun stored(text: String): Proposition = repository.findAll().single { it.text == text }

        fun reinforcementEvents(): Int = events.count { it is PropositionMerged || it is PropositionReinforced }
    }

    @Test
    fun `a fact from an overlapping message is not counted again by the next window`() {
        val conversation = Conversation(overlapSize = 1)
        conversation.messages += "Bob: How is work?"
        conversation.drain()
        conversation.messages += "Alice: I work at Acme."
        conversation.drain()
        assertEquals(0, conversation.stored(alice).reinforceCount)
        conversation.events.clear()
        conversation.shown.clear()

        conversation.messages += "Bob: Good for you."
        conversation.drain()

        assertEquals(0, conversation.stored(alice).reinforceCount, "counted once")
        assertEquals(0.6, conversation.stored(alice).confidence, 1e-9)
        assertEquals(0, conversation.reinforcementEvents())
        // The overlapping message still reaches the model, as context it does not extract from.
        val model = conversation.shown.single()
        assertEquals("Bob: Good for you.", model.chunk.text)
        assertEquals("Alice: I work at Acme.", model.chunk.metadata["preceding_text"])
    }

    @Test
    fun `a retry after a crash over a grown source does not count the saved fact again`() {
        val conversation = Conversation(overlapSize = 1)
        conversation.messages += "Alice: I work at Acme."
        conversation.windowSavedThenCrashed()
        assertNull(conversation.bookmark(), "the crashed window is not recorded")
        assertEquals(0, conversation.stored(alice).reinforceCount)
        conversation.events.clear()

        conversation.messages += "Carol: I live in Paris."
        conversation.drain()

        assertEquals(0, conversation.stored(alice).reinforceCount, "the saved fact is counted once")
        assertEquals(0.6, conversation.stored(alice).confidence, 1e-9)
        assertEquals(0, conversation.reinforcementEvents())
        assertEquals(0, conversation.stored(carol).reinforceCount, "the new message's fact is saved once")
        assertEquals(2, conversation.bookmark())
    }

    @Test
    fun `a retry of the same window after a crash counts the saved fact once`() {
        val conversation = Conversation()
        conversation.messages += "Alice: I work at Acme."
        conversation.windowSavedThenCrashed()
        conversation.events.clear()

        val retried = conversation.window()!!

        assertEquals(1, retried.replayedCount)
        assertEquals(0, conversation.stored(alice).reinforceCount)
        assertEquals(0, conversation.reinforcementEvents())
    }

    /**
     * A known limit: the retry keeps the chunk id but reads edited text, so its provenance entry
     * is new and the fact counts once more.
     */
    @Test
    fun `a retry after the saved message was edited counts the fact once more`() {
        val conversation = Conversation()
        conversation.messages += "Alice: I work at Acme."
        conversation.windowSavedThenCrashed()

        conversation.messages[0] = "Alice: I work at Acme now."
        conversation.drain()

        assertEquals(1, conversation.stored(alice).reinforceCount)
        assertEquals(1, conversation.stored(alice).grounding.size, "one batch id, two provenance entries")
        assertEquals(2, conversation.stored(alice).provenanceEntries.size)
    }

    @Test
    fun `the same fact stated again in a new message counts once more`() {
        val conversation = Conversation(overlapSize = 1)
        conversation.messages += "Alice: I work at Acme."
        conversation.drain()

        conversation.messages += "Alice: Yes, still at Acme."
        conversation.drain()

        assertEquals(1, conversation.stored(alice).reinforceCount)
        assertEquals(0.78, conversation.stored(alice).confidence, 1e-9)
    }

    @Test
    fun `a batch whose text repeats an earlier batch does not stall the conversation`() {
        val conversation = Conversation(windowSize = 4, overlapSize = 1, triggerInterval = 1)
        conversation.messages += listOf("ping", "pong", "ping", "pong", "Alice: I work at Acme.")

        conversation.drain()

        assertEquals(5, conversation.bookmark(), "every message is read")
        assertEquals(0, conversation.stored(alice).reinforceCount)
        assertEquals("Alice: I work at Acme.", conversation.shown.last().chunk.text)
    }

    @Test
    fun `the same text in another conversation in the same context is analysed`() {
        val repository = InMemoryPropositionRepository()
        val historyStore = InMemoryChunkHistoryStore()
        val first = Conversation(sourceId = "first", repository = repository, historyStore = historyStore)
        val second = Conversation(sourceId = "second", repository = repository, historyStore = historyStore)
        first.messages += "Alice: I work at Acme."
        second.messages += "Alice: I work at Acme."
        first.drain()

        assertNotNull(second.window(), "a different conversation saying the same thing is analysed")
        assertEquals(1, second.shown.size)
        assertEquals(1, second.bookmark())
        assertEquals(1, first.stored(alice).reinforceCount, "said in two conversations, so counted twice")
    }

    @Test
    fun `the same batch of the same conversation is not analysed twice`() {
        val inner = InMemoryChunkHistoryStore()
        // A store that has the batch recorded but hands back no bookmark, so only the history of
        // processed batches can stop the second read.
        val forgetsBookmarks = object : ChunkHistoryStore by inner {
            override fun getLastBookmark(key: BookmarkKey): AnalysisBookmark? = null
        }
        val conversation = Conversation(historyStore = forgetsBookmarks)
        conversation.messages += "Alice: I work at Acme."
        conversation.drain()
        conversation.shown.clear()

        assertNull(conversation.window(), "the batch was already recorded")
        assertTrue(conversation.shown.isEmpty())
        assertEquals(0, conversation.stored(alice).reinforceCount)
    }
}
