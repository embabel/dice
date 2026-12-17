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
import com.embabel.common.ai.model.LlmOptions
import com.embabel.dice.common.EntityResolver
import com.embabel.dice.common.SourceAnalysisContext
import com.embabel.dice.common.resolver.AlwaysCreateEntityResolver
import com.embabel.dice.common.support.Sha256ContentHasher
import com.embabel.dice.incremental.WindowItem
import com.embabel.dice.incremental.WindowItems
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.PropositionExtractor
import com.embabel.dice.proposition.SuggestedProposition
import com.embabel.dice.proposition.extraction.LlmPropositionExtractor
import com.embabel.dice.proposition.extraction.PropositionsResult
import com.embabel.dice.provenance.ContentAddressedLocator
import com.embabel.dice.provenance.ProvenanceEntry
import com.embabel.dice.provenance.SourceLocator
import com.embabel.dice.provenance.SourceRevisionRef
import com.embabel.dice.provenance.UriLocator
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock

/**
 * How [PropositionPipeline] stamps provenance on facts read from an incremental window: one entry
 * per grounded item, built only from values that stay the same in every window holding the item.
 */
class ItemProvenanceStampTest {

    private val contextIdValue = "item-provenance-test"
    private val sourceId = "conversation-1"
    private val firstId = WindowItems.groundingId(contextIdValue, sourceId, "msg-1")
    private val secondId = WindowItems.groundingId(contextIdValue, sourceId, "msg-2")
    private val thirdId = WindowItems.groundingId(contextIdValue, sourceId, "msg-3")

    /** A window item as the analyzer writes it: a label line, then the item's own text. */
    private class Part(val id: String, val itemId: String, val text: String)

    /**
     * Builds a window chunk whose metadata spans cover each item's text, label excluded.
     *
     * The chunk id is derived from the items the way the analyzer derives it, because a window whose
     * id does not match its items is not trusted. [name] only tells windows apart at the call site.
     */
    @Suppress("UNUSED_PARAMETER")
    private fun window(name: String, vararg parts: Part): Chunk {
        val text = StringBuilder()
        val entries = mutableListOf<Map<String, Any>>()
        val items = mutableListOf<WindowItem>()
        parts.forEachIndexed { index, part ->
            if (index > 0) text.append("\n\n")
            text.append("--- item ${index + 1} ---\n")
            val start = text.length
            text.append(part.text)
            entries += mapOf("id" to part.id, "itemId" to part.itemId, "start" to start, "end" to text.length)
            items += WindowItem(part.id, part.itemId, start, text.length)
        }
        return Chunk.create(
            text = text.toString(),
            parentId = sourceId,
            id = WindowItems.windowChunkId(
                contextIdValue, sourceId, 0, parts.size, WindowItems.windowKey(items, text.toString()),
            ),
            metadata = mapOf(
                "source_id" to sourceId,
                "start_index" to 0,
                "end_index" to parts.size,
                WindowItems.METADATA_KEY to entries,
            ),
        )
    }

    private val first = Part(firstId, "msg-1", "user: I moved to Lisbon last spring.")
    private val second = Part(secondId, "msg-2", "assistant: How do you like it?")
    private val third = Part(thirdId, "msg-3", "user: I love the light there.")

    private fun context(
        sourceLocator: SourceLocator? = null,
        revision: String? = null,
    ): SourceAnalysisContext {
        val base = SourceAnalysisContext(
            schema = mock(DataDictionary::class.java),
            entityResolver = mock(EntityResolver::class.java),
            contextId = ContextId(contextIdValue),
            sourceLocator = sourceLocator,
        )
        return if (revision == null) base
        else base.withSourceRevision(SourceRevisionRef(sourceLocator!!.key(), revision))
    }

    private fun fact(grounding: List<String>, text: String = "The user lives in Lisbon"): Proposition =
        Proposition(
            contextId = ContextId(contextIdValue),
            text = text,
            mentions = emptyList(),
            confidence = 0.9,
            grounding = grounding,
        )

    /** The window entry every non-attributed fact gets, built here rather than read from the code. */
    private fun windowEntry(chunk: Chunk, context: SourceAnalysisContext): ProvenanceEntry {
        val hash = Sha256ContentHasher.hash(chunk.text)
        return ProvenanceEntry(
            locator = context.sourceLocator ?: ContentAddressedLocator(hash),
            chunkId = chunk.id,
            contentHash = hash,
            sourceRevision = context.sourceRevision?.sourceRevision,
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun stamp(
        propositions: List<Proposition>,
        chunk: Chunk,
        context: SourceAnalysisContext,
    ): List<Proposition> {
        val pipeline = PropositionPipeline.withExtractor(mock(PropositionExtractor::class.java))
        val method = PropositionPipeline::class.java.getDeclaredMethod(
            "stampProvenance",
            List::class.java,
            Chunk::class.java,
            SourceAnalysisContext::class.java,
        )
        method.isAccessible = true
        return method.invoke(pipeline, propositions, chunk, context) as List<Proposition>
    }

    @Test
    fun `E1 an attributed fact gets one entry per grounded item in grounding order`() {
        val chunk = window("window-1", first, second, third)
        val stamped = stamp(listOf(fact(listOf(secondId, firstId))), chunk, context()).single()

        val entries = stamped.provenanceEntries
        assertEquals(2, entries.size)
        listOf(second to entries[0], first to entries[1]).forEach { (part, entry) ->
            val hash = Sha256ContentHasher.hash(part.text)
            assertEquals(ContentAddressedLocator(hash), entry.locator)
            assertEquals("content:$hash", entry.locator.key())
            assertEquals(part.id, entry.chunkId)
            assertEquals(hash, entry.contentHash)
            assertNull(entry.startOffset)
            assertNull(entry.endOffset)
            assertNull(entry.sourceRevision)
        }
    }

    @Test
    fun `E2 the same item read in two different windows gets equal entries`() {
        val locator = UriLocator("https://example.com/conversation-1")
        val early = window("window-early", first, second)
        val earlier = Part(WindowItems.groundingId(contextIdValue, sourceId, "msg-0"), "msg-0", "user: hello again")
        val late = window("window-late", earlier, first, second, third)
        // The item sits at a different place in each window, so its offsets differ.
        assertNotEquals(
            WindowItems.of(early).single { it.id == secondId }.startOffset,
            WindowItems.of(late).single { it.id == secondId }.startOffset,
        )

        val fromEarly = stamp(listOf(fact(listOf(secondId))), early, context(locator, "revision-1")).single()
        val fromLate = stamp(listOf(fact(listOf(secondId))), late, context(locator, "revision-2")).single()

        assertEquals(1, fromEarly.provenanceEntries.size)
        assertEquals(fromEarly.provenanceEntries, fromLate.provenanceEntries)
        assertNull(fromEarly.provenanceEntries.single().sourceRevision)
    }

    @Test
    fun `E3 a fact grounded on the chunk id keeps the window entry`() {
        val locator = UriLocator("https://example.com/conversation-1")
        val chunk = window("window-1", first, second)
        val context = context(locator, "revision-3")

        val stamped = stamp(listOf(fact(listOf(chunk.id))), chunk, context).single()

        assertEquals(listOf(windowEntry(chunk, context)), stamped.provenanceEntries)
        assertEquals(chunk.id, stamped.provenanceEntries.single().chunkId)
        assertEquals("revision-3", stamped.provenanceEntries.single().sourceRevision)
    }

    @Test
    fun `E4 a fact grounded on an item and an unknown id keeps the window entry`() {
        val chunk = window("window-1", first, second)
        val context = context()

        val stamped = stamp(listOf(fact(listOf(firstId, "other-id"))), chunk, context).single()

        assertEquals(listOf(windowEntry(chunk, context)), stamped.provenanceEntries)
    }

    @Test
    fun `E5 a fact with empty grounding keeps the window entry`() {
        val chunk = window("window-1", first, second)
        val context = context()

        val stamped = stamp(listOf(fact(emptyList())), chunk, context).single()

        assertEquals(listOf(windowEntry(chunk, context)), stamped.provenanceEntries)
    }

    @Test
    fun `E6 every fact of a chunk with no window items gets the window entry`() {
        val chunk = Chunk.create(text = "Alice lives in Paris", parentId = "doc", id = "plain-chunk")
        val stamped = stamp(
            listOf(fact(emptyList()), fact(listOf("plain-chunk")), fact(listOf(firstId))),
            chunk,
            context(),
        )

        val expected = ProvenanceEntry(
            locator = ContentAddressedLocator(Sha256ContentHasher.hash("Alice lives in Paris")),
            chunkId = "plain-chunk",
            contentHash = Sha256ContentHasher.hash("Alice lives in Paris"),
        )
        assertEquals(3, stamped.size)
        stamped.forEach { assertEquals(listOf(expected), it.provenanceEntries) }
    }

    @Test
    fun `E7 item entries use the context locator when set and their own item hash otherwise`() {
        val chunk = window("window-1", first, second)
        val locator = UriLocator("https://example.com/conversation-1")

        val withLocator = stamp(listOf(fact(listOf(firstId, secondId))), chunk, context(locator)).single()
        withLocator.provenanceEntries.forEach { assertSame(locator, it.locator) }

        val without = stamp(listOf(fact(listOf(firstId, secondId))), chunk, context()).single()
        assertEquals(
            listOf(
                ContentAddressedLocator(Sha256ContentHasher.hash(first.text)),
                ContentAddressedLocator(Sha256ContentHasher.hash(second.text)),
            ),
            without.provenanceEntries.map { it.locator },
        )
        assertNotEquals(without.provenanceEntries[0].locator, without.provenanceEntries[1].locator)
    }

    @Test
    fun `E8 a window built for one context and processed under another keeps no grounding from the first`() {
        val chunk = window("window-1", first, second)
        val otherContext = SourceAnalysisContext(
            schema = DataDictionary.fromClasses("test"),
            entityResolver = AlwaysCreateEntityResolver,
            contextId = ContextId("other-context"),
        )
        val ai = mockk<Ai>()
        val runner = mockk<PromptRunner>()
        val creating = mockk<PromptRunner.Creating<PropositionsResult>>()
        every { ai.withLlm(any<LlmOptions>()) } returns runner
        every { runner.withId(any()) } returns runner
        every { runner.creating(PropositionsResult::class.java) } returns creating
        every { creating.withExamples(any<Iterable<CreationExample<PropositionsResult>>>()) } returns creating
        every { creating.fromTemplate(any(), any()) } returns PropositionsResult(
            listOf(SuggestedProposition(text = "The user lives in Lisbon", confidence = 0.9, grounding = listOf("1"))),
        )
        val pipeline = PropositionPipeline.withExtractor(LlmPropositionExtractor.withLlm(LlmOptions()).withAi(ai))

        val proposition = pipeline.processChunk(chunk, otherContext).propositions.single()

        assertFalse(firstId in proposition.grounding, "grounding ${proposition.grounding}")
        assertEquals(listOf(chunk.id), proposition.grounding)
        assertFalse(proposition.provenanceEntries.any { it.chunkId == firstId }, "provenance ${proposition.provenanceEntries}")
        assertEquals(listOf(windowEntry(chunk, otherContext)), proposition.provenanceEntries)
    }
}
