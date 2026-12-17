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
import com.embabel.agent.rag.model.SimpleNamedEntityData
import com.embabel.agent.rag.service.NamedEntityDataRepository
import com.embabel.agent.rag.service.RelationshipData
import com.embabel.agent.rag.service.RetrievableIdentifier
import com.embabel.agent.rag.service.support.InMemoryNamedEntityDataRepository
import com.embabel.common.ai.model.LlmOptions
import com.embabel.dice.common.DiceEvent
import com.embabel.dice.common.PropositionMerged
import com.embabel.dice.common.PropositionReinforced
import com.embabel.dice.common.SourceAnalysisContext
import com.embabel.dice.common.resolver.AlwaysCreateEntityResolver
import com.embabel.dice.common.support.Sha256ContentHasher
import com.embabel.dice.incremental.BookmarkKey
import com.embabel.dice.incremental.InMemoryChunkHistoryStore
import com.embabel.dice.incremental.IncrementalSource
import com.embabel.dice.incremental.IncrementalSourceFormatter
import com.embabel.dice.incremental.ItemwiseFormatter
import com.embabel.dice.incremental.WindowConfig
import com.embabel.dice.incremental.WindowItems
import com.embabel.dice.pipeline.ChunkPropositionResult
import com.embabel.dice.pipeline.PropositionPipeline
import com.embabel.dice.projection.grounding.GroundingWiringService
import com.embabel.dice.projection.memory.collector.GroundingOverlapSignalScorer
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.RelationshipTypes
import com.embabel.dice.proposition.SuggestedProposition
import com.embabel.dice.proposition.extraction.LlmPropositionExtractor
import com.embabel.dice.proposition.extraction.PropositionsResult
import com.embabel.dice.proposition.extraction.TemplateModel
import com.embabel.dice.proposition.revision.LlmPropositionReviser
import com.embabel.dice.proposition.revision.RevisionResult
import com.embabel.dice.proposition.store.InMemoryPropositionRepository
import com.embabel.dice.provenance.ContentAddressedLocator
import com.embabel.dice.provenance.ProvenanceEntry
import com.embabel.dice.spi.CandidatePair
import com.embabel.dice.text2graph.builder.Person
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * A fact drawn from a message that was already saved counts once, however many later windows
 * read that message again.
 *
 * Each test drives real incremental windows through the real [LlmPropositionExtractor] with a
 * stubbed model, provenance stamping, revision and save into an in-memory store, then checks the
 * stored state. The stubbed model answers by what each labelled item says: a statement whose key
 * word appears in an item is attributed to that item's label number.
 *
 * A new fact starts with a reinforce count of 0, so a fact counted once has a reinforce count of
 * 0 and a fact counted twice has a reinforce count of 1.
 */
class ReplayDoubleCountRegressionTest {

    private val schema = DataDictionary.fromClasses("replay-double-count", Person::class.java)

    /** The confidence the stubbed model gives every statement. */
    private val modelConfidence = 0.6

    /** The confidence an identical restatement lifts a stored fact to: 0.6 + 0.6 * 0.3. */
    private val reinforcedConfidence = 0.78

    private val alice = "Alice works at Acme"

    /** The model attributes each statement to every item whose text holds its key word. */
    private fun byItemText(vararg facts: Pair<String, String>): (List<String>) -> List<SuggestedProposition> =
        { items ->
            facts.mapNotNull { (key, text) ->
                val numbers = items.withIndex().filter { key in it.value }.map { (it.index + 1).toString() }
                if (numbers.isEmpty()) null
                else SuggestedProposition(text = text, confidence = modelConfidence, grounding = numbers)
            }
        }

    /** The model states each fact whose key word is in the window but names no valid item for it. */
    private fun namingNoItem(vararg facts: Pair<String, String>): (List<String>) -> List<SuggestedProposition> =
        { items ->
            facts.filter { (key, _) -> items.any { key in it } }.map { (_, text) ->
                SuggestedProposition(text = text, confidence = modelConfidence, grounding = listOf("0", "9"))
            }
        }

    /**
     * One conversation `conv` read in windows by a real analyzer, extractor, pipeline and reviser.
     *
     * @param contextId The context the conversation is read in.
     * @param repository Where facts are stored.
     * @param entities Where entities and structural edges go.
     */
    private inner class Conversation(
        val contextId: ContextId = ContextId("replay"),
        val repository: InMemoryPropositionRepository = InMemoryPropositionRepository(),
        var entities: NamedEntityDataRepository = InMemoryNamedEntityDataRepository(schema),
        windowSize: Int = 4,
        overlapSize: Int = 1,
        triggerInterval: Int = 1,
    ) {
        val messages = mutableListOf<String>()
        val events = mutableListOf<DiceEvent>()

        /** Every window chunk the model was shown, by chunk id. */
        private val seenChunks = mutableMapOf<String, Chunk>()

        /** What the stubbed model answers, given the bodies of the window's items in label order. */
        var reply: (List<String>) -> List<SuggestedProposition> = { emptyList() }

        val context = SourceAnalysisContext(
            schema = schema,
            entityResolver = AlwaysCreateEntityResolver,
            contextId = contextId,
        )

        private val source = object : IncrementalSource<String> {
            override val id: String = "conv"
            override val size: Int get() = messages.size
            override fun getItems(start: Int, end: Int): List<String> = messages.subList(start, end).toList()
        }

        private val historyStore = InMemoryChunkHistoryStore()

        private val analyzer = PropositionIncrementalAnalyzer(
            pipeline = PropositionPipeline
                .withExtractor(extractor())
                .withRevision(LlmPropositionReviser(llmOptions = mockk(), ai = mockk()), repository)
                .withEventListener { events.add(it) },
            historyStore = historyStore,
            formatter = object : IncrementalSourceFormatter<String>, ItemwiseFormatter {
                override fun format(items: List<String>): String = items.joinToString("\n")
            },
            config = WindowConfig(windowSize = windowSize, overlapSize = overlapSize, triggerInterval = triggerInterval),
        )

        /** The real extractor over a model stub that answers through [reply]. */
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
                seenChunks[chunk.id] = chunk
                val bodies = WindowItems.of(chunk).map { chunk.text.substring(it.startOffset, it.endOffset) }
                PropositionsResult(reply(bodies))
            }
            return LlmPropositionExtractor.withLlm(LlmOptions()).withAi(ai)
        }

        /** Analyses the next window, saves its result, and records the window. */
        fun window(): ChunkPropositionResult {
            events.clear()
            return analyzer.analyzeThenRecord(source, context) { it.persist(repository, entities) }!!
        }

        /** Analyses the next window and saves its result, then fails so the window is not recorded. */
        fun windowSavedThenCrashed(): ChunkPropositionResult {
            events.clear()
            var saved: ChunkPropositionResult? = null
            assertThrows(IllegalStateException::class.java) {
                analyzer.analyzeThenRecord(source, context) {
                    it.persist(repository, entities)
                    saved = it
                    throw IllegalStateException("crashed after the save")
                }
            }
            return saved!!
        }

        /** The source position the next window continues from, or null when no window was recorded. */
        fun bookmark(): Int? = historyStore.getLastBookmark(BookmarkKey(contextId, "conv"))?.endIndex

        /** The source item ids of the window chunk [result] came from, in label order. */
        fun itemIdsOf(result: ChunkPropositionResult): List<String> = WindowItems.of(lastChunk(result)).map { it.itemId }

        /** The window chunk [result] came from. */
        fun lastChunk(result: ChunkPropositionResult): Chunk = seenChunks.getValue(result.chunkId)

        /** The grounding id of message [index]. */
        fun itemId(index: Int): String = WindowItems.groundingId(contextId.value, "conv", "conv#$index")

        /** The provenance entry a fact drawn from message [index] carries, with all six fields. */
        fun itemEntry(index: Int): ProvenanceEntry {
            val hash = Sha256ContentHasher.hash(messages[index])
            return ProvenanceEntry(
                locator = ContentAddressedLocator(hash),
                chunkId = itemId(index),
                startOffset = null,
                endOffset = null,
                contentHash = hash,
                sourceRevision = null,
            )
        }

        /** The one stored fact in this context with [text]. */
        fun stored(text: String): Proposition =
            repository.findAll().single { it.contextId == contextId && it.text == text }

        /** No reinforcement or merge event fired in the last window. */
        fun assertNoReinforcementEvent() {
            assertTrue(events.none { it is PropositionMerged || it is PropositionReinforced }, "events: $events")
        }
    }

    /** The one revision result for [text]. */
    private fun ChunkPropositionResult.resultFor(text: String): RevisionResult =
        revisionResults.single {
            when (it) {
                is RevisionResult.New -> it.proposition.text == text
                is RevisionResult.Merged -> it.revised.text == text
                is RevisionResult.Reinforced -> it.revised.text == text
                else -> false
            }
        }

    /**
     * The window replayed [text]: the result is a replay, no reinforcement event fired, and the
     * stored fact is exactly [before], down to its grounding, every entry field, confidence and
     * reinforce count.
     */
    private fun assertReplay(
        conversation: Conversation,
        result: ChunkPropositionResult,
        text: String,
        before: Proposition,
        grounding: List<String>,
        entries: List<ProvenanceEntry>,
        confidence: Double,
        reinforceCount: Int,
    ) {
        val revision = result.resultFor(text)
        assertTrue(revision.isReplay, "a replay: $revision")
        assertEquals(1, result.replayedCount)
        conversation.assertNoReinforcementEvent()
        val after = conversation.stored(text)
        assertEquals(before, after)
        assertEquals(grounding, after.grounding)
        assertEquals(entries, after.provenanceEntries)
        assertEquals(confidence, after.confidence, 1e-9)
        assertEquals(reinforceCount, after.reinforceCount)
    }

    @Test
    fun `a - a crash retry over a grown window replays the fact from the saved message`() {
        val conversation = Conversation()
        conversation.reply = byItemText("Acme" to alice)
        conversation.messages += "Alice: I work at Acme."
        conversation.windowSavedThenCrashed()
        assertEquals(null, conversation.bookmark(), "the crashed window is not recorded")
        val before = conversation.stored(alice)
        assertEquals(listOf(conversation.itemId(0)), before.grounding)
        assertEquals(listOf(conversation.itemEntry(0)), before.provenanceEntries)
        assertEquals(0, before.reinforceCount)

        conversation.messages += "Bob: Nice to hear."
        val retried = conversation.window()

        assertEquals(listOf("conv#0", "conv#1"), conversation.itemIdsOf(retried), "the retry reads [m1, m2]")
        assertReplay(
            conversation, retried, alice, before,
            grounding = listOf(conversation.itemId(0)),
            entries = listOf(conversation.itemEntry(0)),
            confidence = modelConfidence,
            reinforceCount = 0,
        )
    }

    @Test
    fun `b - an overlap re-read replays the fact drawn from the overlapping message`() {
        val conversation = Conversation(overlapSize = 1)
        conversation.reply = byItemText("Acme" to alice)
        conversation.messages += listOf("Bob: How is work?", "Alice: I work at Acme.")
        val first = conversation.window()
        assertTrue(first.resultFor(alice) is RevisionResult.New)
        val before = conversation.stored(alice)

        conversation.messages += "Bob: Good for you."
        val second = conversation.window()

        assertEquals(listOf("conv#1", "conv#2"), conversation.itemIdsOf(second), "the second window is [m2, m3]")
        assertNotEquals(first.chunkId, second.chunkId)
        assertReplay(
            conversation, second, alice, before,
            grounding = listOf(conversation.itemId(1)),
            entries = listOf(conversation.itemEntry(1)),
            confidence = modelConfidence,
            reinforceCount = 0,
        )
    }

    /** Saves the fact from m1, then reads [m1, m2] where m2 states it again. */
    private fun restatedInSecondMessage(conversation: Conversation): ChunkPropositionResult {
        conversation.reply = byItemText("Acme" to alice)
        conversation.messages += "Alice: I work at Acme."
        conversation.window()
        conversation.messages += "Alice: Yes, still at Acme."
        return conversation.window()
    }

    @Test
    fun `c - the same fact restated in a new message counts once more`() {
        val conversation = Conversation()

        val result = restatedInSecondMessage(conversation)

        val revision = result.resultFor(alice)
        assertFalse(revision.isReplay, "new evidence: $revision")
        assertEquals(0, result.replayedCount)
        assertEquals(1, conversation.events.count { it is PropositionMerged || it is PropositionReinforced })
        val stored = conversation.stored(alice)
        assertEquals(listOf(conversation.itemId(0), conversation.itemId(1)), stored.grounding)
        assertEquals(listOf(conversation.itemEntry(0), conversation.itemEntry(1)), stored.provenanceEntries)
        assertEquals(reinforcedConfidence, stored.confidence, 1e-9)
        assertEquals(1, stored.reinforceCount)
    }

    @Test
    fun `d - a model that names no item grounds on the window chunk and a grown window counts again`() {
        val conversation = Conversation(triggerInterval = 2)
        conversation.reply = namingNoItem("Acme" to alice)
        conversation.messages += listOf("Alice: I work at Acme.", "Bob: Nice to hear.")
        val first = conversation.windowSavedThenCrashed()
        val firstChunk = conversation.lastChunk(first)
        val windowHash = Sha256ContentHasher.hash(firstChunk.text)
        val windowEntry = ProvenanceEntry(
            locator = ContentAddressedLocator(windowHash),
            chunkId = firstChunk.id,
            startOffset = null,
            endOffset = null,
            contentHash = windowHash,
            sourceRevision = null,
        )
        val saved = conversation.stored(alice)
        assertEquals(listOf(firstChunk.id), saved.grounding)
        assertEquals(listOf(windowEntry), saved.provenanceEntries)
        assertEquals(0, saved.reinforceCount)

        conversation.messages += listOf("Carol: Hello.", "Dan: Hi.")
        val second = conversation.window()

        val secondChunk = conversation.lastChunk(second)
        assertEquals(4, WindowItems.of(secondChunk).size, "the same items with a grown end")
        assertNotEquals(firstChunk.id, secondChunk.id)
        assertFalse(second.resultFor(alice).isReplay)
        val stored = conversation.stored(alice)
        assertEquals(listOf(firstChunk.id, secondChunk.id), stored.grounding)
        // Counted twice, as before item attribution: a reinforce count of 1.
        assertEquals(1, stored.reinforceCount)
    }

    @Test
    fun `e - the stated residual - a retry whose model names no item counts the fact once more`() {
        val conversation = Conversation()
        conversation.reply = byItemText("Acme" to alice)
        conversation.messages += "Alice: I work at Acme."
        conversation.windowSavedThenCrashed()
        assertEquals(listOf(conversation.itemId(0)), conversation.stored(alice).grounding)

        conversation.reply = namingNoItem("Acme" to alice)
        val retried = conversation.window()

        val chunk = conversation.lastChunk(retried)
        assertFalse(retried.resultFor(alice).isReplay)
        val stored = conversation.stored(alice)
        assertEquals(listOf(conversation.itemId(0), chunk.id), stored.grounding)
        assertEquals(1, stored.reinforceCount)
        assertEquals(reinforcedConfidence, stored.confidence, 1e-9)
    }

    /**
     * The first attempt grounds the fact on the whole window and crashes after saving. The retry
     * over the same messages names the item instead, and that counts the fact once more.
     */
    @Test
    fun `i - the stated residual - a retry that names the item after a window grounding counts again`() {
        val conversation = Conversation()
        conversation.reply = namingNoItem("Acme" to alice)
        conversation.messages += "Alice: I work at Acme."
        val first = conversation.windowSavedThenCrashed()
        val firstChunkId = conversation.lastChunk(first).id
        assertEquals(listOf(firstChunkId), conversation.stored(alice).grounding)

        conversation.reply = byItemText("Acme" to alice)
        val retried = conversation.window()

        // Pins the documented mixed-grounding limit (analyze-conversations.adoc, and source-item-attribution.md "Residual cases"): update this test when that limit is fixed.
        assertFalse(retried.resultFor(alice).isReplay)
        val stored = conversation.stored(alice)
        assertEquals(listOf(firstChunkId, conversation.itemId(0)), stored.grounding)
        assertEquals(1, stored.reinforceCount)
        assertEquals(reinforcedConfidence, stored.confidence, 1e-9)
    }

    /**
     * The first window grounds the fact on its message. The next window shares that message but
     * the model names no item, so the fact is grounded on the window and counts once more.
     */
    @Test
    fun `k - the stated residual - an overlapping window that names no item after item grounding counts again`() {
        val conversation = Conversation(overlapSize = 1)
        conversation.reply = byItemText("Acme" to alice)
        conversation.messages += listOf("Bob: How is work?", "Alice: I work at Acme.")
        conversation.window()
        assertEquals(listOf(conversation.itemId(1)), conversation.stored(alice).grounding)

        conversation.messages += "Bob: Good for you."
        conversation.reply = namingNoItem("Acme" to alice)
        val second = conversation.window()

        assertEquals(listOf("conv#1", "conv#2"), conversation.itemIdsOf(second), "the second window is [m2, m3]")
        // Pins the documented mixed-grounding limit (analyze-conversations.adoc, and source-item-attribution.md "Residual cases"): update this test when that limit is fixed.
        assertFalse(second.resultFor(alice).isReplay)
        val stored = conversation.stored(alice)
        assertEquals(listOf(conversation.itemId(1), second.chunkId), stored.grounding)
        assertEquals(1, stored.reinforceCount)
        assertEquals(reinforcedConfidence, stored.confidence, 1e-9)
    }

    /**
     * The first window grounds the fact on the whole window. The next window shares the message
     * and the model names the item this time, so the fact counts once more.
     */
    @Test
    fun `l - the stated residual - an overlapping window that names the item after window grounding counts again`() {
        val conversation = Conversation(overlapSize = 1)
        conversation.reply = namingNoItem("Acme" to alice)
        conversation.messages += listOf("Bob: How is work?", "Alice: I work at Acme.")
        val first = conversation.window()
        assertEquals(listOf(first.chunkId), conversation.stored(alice).grounding)

        conversation.messages += "Bob: Good for you."
        conversation.reply = byItemText("Acme" to alice)
        val second = conversation.window()

        assertEquals(listOf("conv#1", "conv#2"), conversation.itemIdsOf(second), "the second window is [m2, m3]")
        // Pins the documented mixed-grounding limit (analyze-conversations.adoc, and source-item-attribution.md "Residual cases"): update this test when that limit is fixed.
        assertFalse(second.resultFor(alice).isReplay)
        val stored = conversation.stored(alice)
        assertEquals(listOf(first.chunkId, conversation.itemId(1)), stored.grounding)
        assertEquals(1, stored.reinforceCount)
        assertEquals(reinforcedConfidence, stored.confidence, 1e-9)
    }

    @Test
    fun `f - two contexts reading the same source never share an item grounding id`() {
        val repository = InMemoryPropositionRepository()
        val first = Conversation(contextId = ContextId("first"), repository = repository)
        val second = Conversation(contextId = ContextId("second"), repository = repository)
        listOf(first, second).forEach {
            it.reply = byItemText("Acme" to alice)
            it.messages += "Alice: I work at Acme."
        }
        assertNotEquals(first.itemId(0), second.itemId(0))

        first.window()
        val savedInFirst = first.stored(alice)
        val result = second.window()

        assertTrue(result.resultFor(alice) is RevisionResult.New, "new evidence in the second context")
        assertEquals(savedInFirst, first.stored(alice))
        val savedInSecond = second.stored(alice)
        assertNotEquals(savedInFirst.id, savedInSecond.id)
        assertEquals(listOf(first.itemId(0)), savedInFirst.grounding)
        assertEquals(listOf(first.itemEntry(0)), savedInFirst.provenanceEntries)
        assertEquals(listOf(second.itemId(0)), savedInSecond.grounding)
        assertNotEquals(savedInFirst.grounding, savedInSecond.grounding)
        assertEquals(listOf(second.itemEntry(0)), savedInSecond.provenanceEntries)
        assertEquals(0, savedInSecond.reinforceCount)
    }

    @Test
    fun `g - a fact stored before item attribution is reinforced once and then replayed`() {
        val conversation = Conversation()
        val oldEntry = ProvenanceEntry(
            locator = ContentAddressedLocator("old-window-hash"),
            chunkId = "old-window-chunk",
            contentHash = "old-window-hash",
        )
        conversation.repository.save(
            Proposition(
                contextId = conversation.contextId,
                text = alice,
                mentions = emptyList(),
                confidence = modelConfidence,
                grounding = listOf("old-window-chunk"),
            ).withProvenanceEntries(listOf(oldEntry)),
        )
        conversation.reply = byItemText("Acme" to alice)
        conversation.messages += "Alice: I work at Acme."

        val first = conversation.window()

        assertFalse(first.resultFor(alice).isReplay)
        val reinforced = conversation.stored(alice)
        assertEquals(listOf("old-window-chunk", conversation.itemId(0)), reinforced.grounding)
        assertEquals(listOf(oldEntry, conversation.itemEntry(0)), reinforced.provenanceEntries)
        assertEquals(reinforcedConfidence, reinforced.confidence, 1e-9)
        assertEquals(1, reinforced.reinforceCount)

        conversation.messages += "Bob: Nice to hear."
        val second = conversation.window()

        assertReplay(
            conversation, second, alice, reinforced,
            grounding = listOf("old-window-chunk", conversation.itemId(0)),
            entries = listOf(oldEntry, conversation.itemEntry(0)),
            confidence = reinforcedConfidence,
            reinforceCount = 1,
        )
    }

    @Test
    fun `h - grounding edges go to item ids with no chunk node, and grounding wiring skips them`() {
        val entities = spyk(InMemoryNamedEntityDataRepository(schema))
        val edges = mutableListOf<Triple<RetrievableIdentifier, RetrievableIdentifier, RelationshipData>>()
        every { entities.mergeRelationship(any(), any(), any()) } answers {
            edges += Triple(firstArg(), secondArg(), thirdArg())
            callOriginal()
        }
        val conversation = Conversation(entities = entities)

        restatedInSecondMessage(conversation)

        val stored = conversation.stored(alice)
        val chunkEdges = edges
            .filter { it.second.id == stored.id && it.third.name == RelationshipTypes.HAS_PROPOSITION }
            .map { it.first.id }
            .distinct()
        assertEquals(listOf(conversation.itemId(0), conversation.itemId(1)), chunkEdges)

        val windowGrounded = Proposition(
            contextId = conversation.contextId,
            text = "Bob met Alice",
            mentions = emptyList(),
            confidence = modelConfidence,
            grounding = listOf("window-chunk-1", "source-document"),
        )
        // A node that does exist is wired, so the skips below are not the service skipping everything.
        entities.save(
            SimpleNamedEntityData(
                id = "source-document",
                name = "Source document",
                description = "Source document",
                labels = setOf("Person", "__Entity__"),
                properties = emptyMap(),
            ),
        )
        val report = GroundingWiringService(entities).wire(listOf(stored, windowGrounded))
        assertEquals(GroundingWiringService.GroundingReport(2, 4, 1, 3, 0), report)
    }

    @Test
    fun `j - facts attributed to different items share no grounding and to one item share all`() {
        val conversation = Conversation(triggerInterval = 2)
        conversation.reply = byItemText(
            "Acme" to alice,
            "Leeds" to "Alice lives in Leeds",
            "chess" to "Bob plays chess",
        )
        conversation.messages += listOf("Alice: I work at Acme and live in Leeds.", "Bob: I play chess.")
        conversation.window()

        val acme = conversation.stored(alice)
        val leeds = conversation.stored("Alice lives in Leeds")
        val chess = conversation.stored("Bob plays chess")
        val scorer = GroundingOverlapSignalScorer()
        assertEquals(0.0, scorer.score(CandidatePair(acme, chess), conversation.contextId)!!.score, 0.0)
        assertEquals(1.0, scorer.score(CandidatePair(acme, leeds), conversation.contextId)!!.score, 0.0)
    }
}
