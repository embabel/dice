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
package com.embabel.dice.pipeline

import com.embabel.agent.api.common.Ai
import com.embabel.agent.api.common.CreationExample
import com.embabel.agent.api.common.PromptRunner
import com.embabel.agent.core.ContextId
import com.embabel.agent.core.DataDictionary
import com.embabel.agent.rag.model.Chunk
import com.embabel.agent.rag.service.support.InMemoryNamedEntityDataRepository
import com.embabel.common.ai.model.LlmOptions
import com.embabel.dice.common.DiceEvent
import com.embabel.dice.common.EntityResolver
import com.embabel.dice.common.PropositionMerged
import com.embabel.dice.common.PropositionReinforced
import com.embabel.dice.common.SourceAnalysisContext
import com.embabel.dice.common.resolver.AlwaysCreateEntityResolver
import com.embabel.dice.common.support.Sha256ContentHasher
import com.embabel.dice.incremental.InMemoryChunkHistoryStore
import com.embabel.dice.incremental.IncrementalSource
import com.embabel.dice.incremental.IncrementalSourceFormatter
import com.embabel.dice.incremental.WindowConfig
import com.embabel.dice.incremental.WindowItem
import com.embabel.dice.incremental.WindowItems
import com.embabel.dice.incremental.proposition.PropositionIncrementalAnalyzer
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.PropositionExtractor
import com.embabel.dice.proposition.SuggestedProposition
import com.embabel.dice.proposition.extraction.LlmPropositionExtractor
import com.embabel.dice.proposition.extraction.PropositionsResult
import com.embabel.dice.proposition.revision.LlmPropositionReviser
import com.embabel.dice.proposition.store.InMemoryPropositionRepository
import com.embabel.dice.text2graph.builder.Person
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock

/**
 * A message that ends in a lone UTF-16 surrogate must not hash like a well-formed message
 * (the encoder writes a lone surrogate as a question mark), or editing a message to that form
 * would look like a replay.
 */
class ItemHashMalformedTextTest {

    private val contextIdValue = "item-hash-malformed"
    private val sourceId = "conv"
    private val itemId = WindowItems.groundingId(contextIdValue, sourceId, "msg-1")

    private fun windowOf(body: String): Chunk {
        val text = "--- item 1 ---\n$body"
        val start = "--- item 1 ---\n".length
        val entry = mapOf("id" to itemId, "itemId" to "msg-1", "start" to start, "end" to text.length)
        // The chunk id is derived the way the analyzer derives it, because a window whose id does
        // not match its items is not trusted.
        val key = WindowItems.windowKey(listOf(WindowItem(itemId, "msg-1", start, text.length)), text)
        return Chunk.create(
            text = text,
            parentId = sourceId,
            id = WindowItems.windowChunkId(contextIdValue, sourceId, 0, 1, key),
            metadata = mapOf(
                "source_id" to sourceId,
                "start_index" to 0,
                "end_index" to 1,
                WindowItems.METADATA_KEY to listOf(entry),
            ),
        )
    }

    /** The content hash the pipeline stamps on a fact grounded in a message with [body]. */
    @Suppress("UNCHECKED_CAST")
    private fun itemHash(body: String): String {
        val context = SourceAnalysisContext(
            schema = mock(DataDictionary::class.java),
            entityResolver = mock(EntityResolver::class.java),
            contextId = ContextId(contextIdValue),
        )
        val fact = Proposition(
            contextId = ContextId(contextIdValue),
            text = "Alice works at Acme",
            mentions = emptyList(),
            confidence = 0.9,
            grounding = listOf(itemId),
        )
        val pipeline = PropositionPipeline.withExtractor(mock(PropositionExtractor::class.java))
        val method = PropositionPipeline::class.java.getDeclaredMethod(
            "stampProvenance",
            List::class.java,
            Chunk::class.java,
            SourceAnalysisContext::class.java,
        )
        method.isAccessible = true
        val stamped = method.invoke(pipeline, listOf(fact), windowOf(body), context) as List<Proposition>
        return stamped.single().provenanceEntries.single().contentHash!!
    }

    @Test
    fun `a lone surrogate and the replacement character hash differently`() {
        assertNotEquals(itemHash("Alice works at Acme?\uD800"), itemHash("Alice works at Acme?\uFFFD"))
        assertNotEquals(itemHash("Alice works at Acme?\uDC00"), itemHash("Alice works at Acme?\uFFFD"))
        assertNotEquals(itemHash("Alice works at Acme?\uD800"), itemHash("Alice works at Acme?\uDC00"))
        // Java's UTF-8 encoder turns a lone surrogate into a question mark, so that is the real collision.
        assertNotEquals(itemHash("Alice works at Acme?\uD800"), itemHash("Alice works at Acme??"))
    }

    @Test
    fun `well formed text hashes exactly as the shared hasher does`() {
        listOf("Alice works at Acme?", "caf\u00E9 \uD83D\uDE00 pair", "ends with replacement \uFFFD", "")
            .forEach { body -> assertEquals(Sha256ContentHasher.hash(body), itemHash(body), body) }
    }

    @Test
    fun `an edit to a lone surrogate is new evidence, not a replay`() {
        val schema = DataDictionary.fromClasses("item-hash", Person::class.java)
        val contextId = ContextId("item-hash")
        val repository = InMemoryPropositionRepository()
        val entities = InMemoryNamedEntityDataRepository(schema)
        val events = mutableListOf<DiceEvent>()
        val messages = mutableListOf<String>()

        val ai = mockk<Ai>()
        val runner = mockk<PromptRunner>()
        val creating = mockk<PromptRunner.Creating<PropositionsResult>>()
        every { ai.withLlm(any<LlmOptions>()) } returns runner
        every { runner.withId(any()) } returns runner
        every { runner.creating(PropositionsResult::class.java) } returns creating
        every { creating.withExamples(any<Iterable<CreationExample<PropositionsResult>>>()) } returns creating
        every { creating.fromTemplate(any(), any()) } answers {
            // The model attributes the fact to item 1, the edited message, in every window.
            PropositionsResult(
                listOf(SuggestedProposition(text = "Alice works at Acme", confidence = 0.6, grounding = listOf("1"))),
            )
        }
        val extractor = LlmPropositionExtractor.withLlm(LlmOptions()).withAi(ai)

        val source = object : IncrementalSource<String> {
            override val id: String = sourceId
            override val size: Int get() = messages.size
            override fun getItems(start: Int, end: Int): List<String> = messages.subList(start, end).toList()
        }
        val analyzer = PropositionIncrementalAnalyzer(
            pipeline = PropositionPipeline
                .withExtractor(extractor)
                .withRevision(LlmPropositionReviser(llmOptions = mockk(), ai = mockk()), repository)
                .withEventListener { events.add(it) },
            historyStore = InMemoryChunkHistoryStore(),
            formatter = object : IncrementalSourceFormatter<String> {
                override fun format(items: List<String>): String = items.joinToString("\n")
            },
            config = WindowConfig(windowSize = 4, overlapSize = 1, triggerInterval = 1),
        )
        val context = SourceAnalysisContext(
            schema = schema,
            entityResolver = AlwaysCreateEntityResolver,
            contextId = contextId,
        )
        fun window() = analyzer.analyzeThenRecord(source, context) { it.persist(repository, entities) }!!

        messages += "Alice works at Acme??"
        window()
        assertEquals(0, repository.findAll().single { it.contextId == contextId }.reinforceCount)

        messages[0] = "Alice works at Acme?\uD800"
        messages += "Bob: Nice to hear."
        events.clear()
        val second = window()

        assertEquals(0, second.replayedCount)
        assertEquals(1, events.count { it is PropositionMerged || it is PropositionReinforced })
        assertEquals(1, repository.findAll().single { it.contextId == contextId }.reinforceCount)
    }
}
