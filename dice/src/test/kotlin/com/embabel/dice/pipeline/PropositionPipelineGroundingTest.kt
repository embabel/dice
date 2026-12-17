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
import com.embabel.dice.common.*
import com.embabel.dice.common.filter.MentionFilter
import com.embabel.dice.common.resolver.AlwaysCreateEntityResolver
import com.embabel.dice.incremental.WindowItem
import com.embabel.dice.incremental.WindowItems
import com.embabel.dice.proposition.*
import com.embabel.dice.proposition.extraction.LlmPropositionExtractor
import com.embabel.dice.proposition.extraction.PropositionsResult
import com.embabel.dice.proposition.revision.LlmPropositionReviser
import com.embabel.dice.proposition.revision.PropositionReviser
import com.embabel.dice.proposition.revision.RevisionResult
import com.embabel.dice.proposition.store.InMemoryPropositionRepository
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Checks that the pipeline tests every mention against its own proposition before entity
 * resolution, reports the ones that don't belong, and removes them only when asked to. It also
 * checks grounding: the pipeline keeps whatever grounding the extractor resolved, as main does,
 * and only stamps item provenance when that grounding is this window's own items. The LLM
 * extractor keeps item ids only when it mapped them itself, in the same context.
 */
class PropositionPipelineGroundingTest {

    /** Hands back the same propositions for every chunk, and remembers the mention filter it was given. */
    private class FakeExtractor(private val suggested: SuggestedPropositions) : PropositionExtractor {
        val filtersSeen = mutableListOf<MentionFilter?>()

        override fun extract(chunk: Chunk, context: SourceAnalysisContext): SuggestedPropositions =
            suggested.copy(chunkId = chunk.id)

        override fun toSuggestedEntities(
            suggestedPropositions: SuggestedPropositions,
            context: SourceAnalysisContext,
            sourceText: String?,
            mentionFilter: MentionFilter?,
        ): SuggestedEntities {
            filtersSeen.add(mentionFilter)
            val entities = suggestedPropositions.propositions.flatMap { it.mentions }.map {
                SuggestedEntity(labels = listOf(it.type), name = it.span, summary = it.span, chunkId = suggestedPropositions.chunkId)
            }
            return SuggestedEntities(suggestedEntities = entities, sourceText = sourceText)
        }

        override fun resolvePropositions(
            suggestedPropositions: SuggestedPropositions,
            resolutions: Resolutions<SuggestedEntityResolution>,
            context: SourceAnalysisContext,
        ): List<Proposition> {
            val nameToId = resolutions.resolutions.mapNotNull { r -> r.recommended?.let { r.suggested.name.lowercase() to it.id } }.toMap()
            return suggestedPropositions.propositions.map { sp ->
                Proposition(
                    contextId = context.contextId,
                    text = sp.text,
                    mentions = sp.mentions.map { m ->
                        EntityMention(span = m.span, type = m.type, role = MentionRole.valueOf(m.role), resolvedId = nameToId[m.span.lowercase()])
                    },
                    confidence = sp.confidence,
                    grounding = listOf(suggestedPropositions.chunkId),
                )
            }
        }
    }

    /** Records the names of every entity it is asked to resolve, then creates them all. */
    private class RecordingResolver : EntityResolver {
        val names = mutableListOf<String>()

        override fun resolve(
            suggestedEntities: SuggestedEntities,
            schema: DataDictionary,
        ): Resolutions<SuggestedEntityResolution> {
            names.addAll(suggestedEntities.suggestedEntities.map { it.name })
            return AlwaysCreateEntityResolver.resolve(suggestedEntities, schema)
        }
    }

    private class AllNewReviser : PropositionReviser {
        override fun revise(newProposition: Proposition, repository: PropositionRepository): RevisionResult =
            RevisionResult.New(newProposition)

        override fun classify(newProposition: Proposition, candidates: List<Proposition>) =
            emptyList<com.embabel.dice.proposition.revision.ClassifiedProposition>()
    }

    private val alice = SuggestedMention(span = "Alice", type = "Person", role = "SUBJECT")
    private val carol = SuggestedMention(span = "Carol", type = "Person", role = "OBJECT")
    private val aliceMetBob = "Alice met Bob"

    private fun suggested(vararg propositions: SuggestedProposition) =
        SuggestedPropositions(chunkId = "ignored", propositions = propositions.toList())

    private fun proposition(text: String, vararg mentions: SuggestedMention) =
        SuggestedProposition(text = text, mentions = mentions.toList(), confidence = 0.9)

    /** One proposition with a grounded mention (Alice) and an ungrounded one (Carol). */
    private fun mixed() = suggested(proposition(aliceMetBob, alice, carol))

    private val resolver = RecordingResolver()
    private val events = RecordingDiceEventListener()

    private fun context() = SourceAnalysisContext(
        schema = DataDictionary.fromClasses("test"),
        entityResolver = resolver,
        contextId = ContextId("grounding-test"),
    )

    private fun chunk(id: String = "chunk-1") = Chunk(id = id, text = "any", metadata = emptyMap(), parentId = "")

    private fun defaultPipeline(extractor: PropositionExtractor) =
        PropositionPipeline.withExtractor(extractor).withEventListener(events)

    private fun dropPipeline(extractor: PropositionExtractor) =
        defaultPipeline(extractor).withUngroundedMentions(UngroundedMentionHandling.DROP)

    @Test
    fun `E1 default pipeline keeps the ungrounded mention and reports it once as KEEP`() {
        val result = defaultPipeline(FakeExtractor(mixed())).processChunk(chunk(), context())
            as ChunkPropositionResult.Success

        assertTrue("Carol" in resolver.names, "resolver should see the ungrounded span: ${resolver.names}")
        assertEquals(listOf("Alice", "Carol"), result.propositions.single().mentions.map { it.span })
        val found = events.eventsOfType<UngroundedMentionsFound>()
        assertEquals(1, found.size)
        assertEquals(UngroundedMentionHandling.KEEP, found.single().handling)
    }

    @Test
    fun `E2 drop pipeline never hands the resolver the ungrounded span`() {
        dropPipeline(FakeExtractor(mixed())).processChunk(chunk(), context())

        assertFalse("Carol" in resolver.names, "resolver saw the ungrounded span: ${resolver.names}")
        assertTrue("Alice" in resolver.names, "resolver should see the grounded span: ${resolver.names}")
    }

    @Test
    fun `E3 drop pipeline leaves only grounded mentions and keeps propositions that lost all of theirs`() {
        val extractor = FakeExtractor(
            suggested(
                proposition(aliceMetBob, alice, carol),
                proposition("It rained all day", SuggestedMention(span = "Dave", type = "Person", role = "OTHER")),
            )
        )
        val result = dropPipeline(extractor).processChunk(chunk(), context()) as ChunkPropositionResult.Success

        assertEquals(listOf(aliceMetBob, "It rained all day"), result.propositions.map { it.text })
        assertEquals(listOf("Alice"), result.propositions[0].mentions.map { it.span })
        assertTrue(result.propositions[1].mentions.isEmpty(), "mentions: ${result.propositions[1].mentions}")
    }

    @Test
    fun `E4 drop pipeline mints no entity for the ungrounded span`() {
        val result = dropPipeline(FakeExtractor(mixed()))
            .processChunk(chunk(), context().withMintNewEntities(true)) as ChunkPropositionResult.Success

        val minted = result.newEntities().map { it.name }
        assertFalse("Carol" in minted, "minted: $minted")
        assertTrue("Alice" in minted, "minted: $minted")
    }

    @Test
    fun `E5 drop pipeline reports each rejected mention with its proposition and reason`() {
        val blank = SuggestedMention(span = " ​ ", type = "Person", role = "OTHER")
        val extractor = FakeExtractor(suggested(proposition(aliceMetBob, alice, carol, blank)))

        dropPipeline(extractor).processChunk(chunk(), context())

        val event = events.eventsOfType<UngroundedMentionsFound>().single()
        assertEquals(ContextId("grounding-test"), event.contextId)
        assertEquals("chunk-1", event.chunkId)
        assertEquals(UngroundedMentionHandling.DROP, event.handling)
        assertEquals(
            listOf(
                UngroundedMention(aliceMetBob, carol, UngroundedMention.Reason.SPAN_NOT_IN_PROPOSITION),
                UngroundedMention(aliceMetBob, blank, UngroundedMention.Reason.BLANK_SPAN),
            ),
            event.mentions,
        )
    }

    @Test
    fun `E6 no event in either mode when every mention is grounded`() {
        val clean = suggested(proposition(aliceMetBob, alice, SuggestedMention(span = "Bob", type = "Person", role = "OBJECT")))

        defaultPipeline(FakeExtractor(clean)).processChunk(chunk(), context())
        dropPipeline(FakeExtractor(clean)).processChunk(chunk(), context())

        assertTrue(events.eventsOfType<UngroundedMentionsFound>().isEmpty(), "events: ${events.events}")
        assertEquals(listOf("Alice", "Bob", "Alice", "Bob"), resolver.names)
    }

    @Test
    fun `E7 drop pipeline drops an ungrounded mention even when it carries a suggested id`() {
        val withId = SuggestedMention(span = "Carol", type = "Person", suggestedId = "person-carol", role = "OBJECT")
        val result = dropPipeline(FakeExtractor(suggested(proposition(aliceMetBob, alice, withId))))
            .processChunk(chunk(), context()) as ChunkPropositionResult.Success

        assertFalse("Carol" in resolver.names, "resolver saw the ungrounded span: ${resolver.names}")
        assertEquals(listOf("Alice"), result.propositions.single().mentions.map { it.span })
    }

    @Test
    fun `E8 process emits one event per chunk with an ungrounded mention, in chunk order`() {
        dropPipeline(FakeExtractor(mixed())).process(listOf(chunk("chunk-a"), chunk("chunk-b")), context())

        assertEquals(
            listOf("chunk-a", "chunk-b"),
            events.eventsOfType<UngroundedMentionsFound>().map { it.chunkId },
        )
    }

    @Test
    fun `E9 copy-builders keep the DROP handling and the extractor is handed no filter`() {
        val filter = object : MentionFilter {
            override fun isValid(mention: SuggestedMention, propositionText: String): Boolean = true
        }
        val filtered = FakeExtractor(mixed())
        defaultPipeline(filtered).withMentionFilter(filter).processChunk(chunk(), context())
        assertEquals(listOf<MentionFilter?>(null), filtered.filtersSeen)

        val dropped: List<(PropositionPipeline) -> PropositionPipeline> = listOf(
            { it.withMentionFilter(filter) },
            { it.withEventListener(events) },
            { it.withExecutionStrategy(SerialExtractionStrategy) },
            { it.withRevision(AllNewReviser(), inMemoryRepo()) },
        )
        dropped.forEachIndexed { i, configure ->
            val probe = RecordingResolver()
            val result = configure(dropPipeline(FakeExtractor(mixed())))
                .processChunk(chunk(), context().copy(entityResolver = probe)) as ChunkPropositionResult.Success
            assertFalse("Carol" in probe.names, "builder $i lost DROP: ${probe.names}")
            assertEquals(listOf("Alice"), result.propositions.single().mentions.map { it.span }, "builder $i")
        }
    }

    @Test
    fun `E10 the event survives a JSON round trip`() {
        val event = UngroundedMentionsFound(
            contextId = ContextId("grounding-test"),
            chunkId = "chunk-1",
            mentions = listOf(UngroundedMention(aliceMetBob, carol, UngroundedMention.Reason.SPAN_NOT_IN_PROPOSITION)),
            handling = UngroundedMentionHandling.DROP,
        )
        val mapper = ObjectMapper().registerKotlinModule().registerModule(JavaTimeModule())
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

        val read = mapper.readValue(mapper.writeValueAsString(event as DiceEvent), DiceEvent::class.java)

        assertTrue(read is UngroundedMentionsFound, "read back as ${read::class}")
        read as UngroundedMentionsFound
        assertEquals(event.chunkId, read.chunkId)
        assertEquals(event.handling, read.handling)
        assertEquals(event.mentions, read.mentions)
    }

    /**
     * Hands back one fact whose grounding is whatever the suggestion carried, the way the LLM
     * extractor keeps a suggestion's item ids, so a test can feed any grounding into the pipeline.
     */
    private class GroundingExtractor(
        private val grounding: List<String>,
        private val emptyMeansChunk: Boolean = true,
    ) : PropositionExtractor {
        override fun extract(chunk: Chunk, context: SourceAnalysisContext): SuggestedPropositions =
            SuggestedPropositions(
                chunkId = chunk.id,
                propositions = listOf(SuggestedProposition(text = "The user lives in Lisbon", confidence = 0.9, grounding = grounding)),
            )

        override fun toSuggestedEntities(
            suggestedPropositions: SuggestedPropositions,
            context: SourceAnalysisContext,
            sourceText: String?,
            mentionFilter: MentionFilter?,
        ): SuggestedEntities = SuggestedEntities(suggestedEntities = emptyList(), sourceText = sourceText)

        override fun resolvePropositions(
            suggestedPropositions: SuggestedPropositions,
            resolutions: Resolutions<SuggestedEntityResolution>,
            context: SourceAnalysisContext,
        ): List<Proposition> = suggestedPropositions.propositions.map { sp ->
            Proposition(
                contextId = context.contextId,
                text = sp.text,
                mentions = emptyList(),
                confidence = sp.confidence,
                grounding = if (emptyMeansChunk) sp.grounding.ifEmpty { listOf(suggestedPropositions.chunkId) } else sp.grounding,
            )
        }
    }

    private val sourceId = "conversation-1"

    private fun itemId(contextId: String, item: String) = WindowItems.groundingId(contextId, sourceId, item)

    /**
     * A window chunk built for [contextId] the way the analyzer writes one: a label line, then each
     * item's text.
     *
     * The chunk id is derived from the items the way the analyzer derives it, because a window whose
     * id does not match its items is not trusted. [name] only tells windows apart at the call site.
     */
    @Suppress("UNUSED_PARAMETER")
    private fun window(name: String, contextId: String, vararg items: Pair<String, String>): Chunk {
        val text = StringBuilder()
        val entries = mutableListOf<Map<String, Any>>()
        val windowItems = mutableListOf<WindowItem>()
        items.forEachIndexed { index, (item, body) ->
            if (index > 0) text.append("\n\n")
            text.append("--- item ${index + 1} ---\n")
            val start = text.length
            text.append(body)
            entries += mapOf("id" to itemId(contextId, item), "itemId" to item, "start" to start, "end" to text.length)
            windowItems += WindowItem(itemId(contextId, item), item, start, text.length)
        }
        return Chunk.create(
            text = text.toString(),
            parentId = sourceId,
            id = WindowItems.windowChunkId(
                contextId, sourceId, 0, items.size, WindowItems.windowKey(windowItems, text.toString()),
            ),
            metadata = mapOf(
                "source_id" to sourceId,
                "start_index" to 0,
                "end_index" to items.size,
                WindowItems.METADATA_KEY to entries,
            ),
        )
    }

    private val moved = "msg-1" to "user: I moved to Lisbon last spring."
    private val asked = "msg-2" to "assistant: How do you like it?"
    private val loved = "msg-3" to "user: I love the light there."

    private fun contextFor(contextId: String) = SourceAnalysisContext(
        schema = DataDictionary.fromClasses("test"),
        entityResolver = AlwaysCreateEntityResolver,
        contextId = ContextId(contextId),
    )

    /** Runs [chunk] through the pipeline with [extractor], and returns the one fact. */
    private fun groundedFact(chunk: Chunk, contextId: String, extractor: PropositionExtractor): Proposition =
        (PropositionPipeline.withExtractor(extractor).processChunk(chunk, contextFor(contextId))
            as ChunkPropositionResult.Success).propositions.single()

    /** Runs [chunk] through the pipeline with an extractor that suggests [grounding], and returns the one fact. */
    private fun groundedFact(chunk: Chunk, contextId: String, grounding: List<String>): Proposition =
        (PropositionPipeline.withExtractor(GroundingExtractor(grounding)).processChunk(chunk, contextFor(contextId))
            as ChunkPropositionResult.Success).propositions.single()

    @Test
    fun `G1 a custom extractor's item ids from another context are kept as written, with chunk provenance`() {
        // The window was built in context A and is read again in B, with A's item id in the custom grounding.
        val builtInA = window("window-1", "ctx-a", moved, asked)
        val fromA = groundedFact(builtInA, "ctx-b", listOf(itemId("ctx-a", "msg-1")))
        assertEquals(listOf(itemId("ctx-a", "msg-1")), fromA.grounding)
        assertEquals(listOf(builtInA.id), fromA.provenanceEntries.map { it.chunkId })

        // The window belongs to B, but the custom grounding carries A's id for the very same item.
        val builtInB = window("window-2", "ctx-b", moved, asked)
        val sameItemFromA = groundedFact(builtInB, "ctx-b", listOf(itemId("ctx-a", "msg-1")))
        assertEquals(listOf(itemId("ctx-a", "msg-1")), sameItemFromA.grounding)
        assertEquals(listOf(builtInB.id), sameItemFromA.provenanceEntries.map { it.chunkId })
    }

    @Test
    fun `G2 a custom extractor's UUID that is not one of this window's items is kept as written, with chunk provenance`() {
        val chunk = window("window-1", "ctx-b", moved, asked)
        val stranger = itemId("ctx-b", "msg-9")

        assertEquals(listOf(stranger), groundedFact(chunk, "ctx-b", listOf(stranger)).grounding)
        val mixed = groundedFact(chunk, "ctx-b", listOf(itemId("ctx-b", "msg-1"), stranger))
        assertEquals(listOf(itemId("ctx-b", "msg-1"), stranger), mixed.grounding)
        assertEquals(listOf(chunk.id), mixed.provenanceEntries.map { it.chunkId })
    }

    @Test
    fun `G3 a custom extractor's UUID on an ordinary chunk is kept as written, with chunk provenance`() {
        val chunk = Chunk.create(text = "Alice joined Acme Corp.", parentId = "src")

        val fact = groundedFact(chunk, "ctx-b", listOf(itemId("ctx-b", "msg-1")))

        assertEquals(listOf(itemId("ctx-b", "msg-1")), fact.grounding)
        assertEquals(listOf(chunk.id), fact.provenanceEntries.map { it.chunkId })
    }

    @Test
    fun `G4 a window keeps its own item ids, so reading an item again is still a replay`() {
        val first = window("window-1", "ctx-b", moved, asked)
        val own = listOf(itemId("ctx-b", "msg-2"), itemId("ctx-b", "msg-1"))
        assertEquals(own, groundedFact(first, "ctx-b", own).grounding)

        val repository = InMemoryPropositionRepository()
        val entities = InMemoryNamedEntityDataRepository(DataDictionary.fromClasses("test"))
        val onlyAsked = listOf(itemId("ctx-b", "msg-2"))
        val pipeline = PropositionPipeline.withExtractor(GroundingExtractor(onlyAsked))
            .withRevision(LlmPropositionReviser(llmOptions = mockk(), ai = mockk()), repository)

        val firstRead = pipeline.processChunk(first, contextFor("ctx-b")) as ChunkPropositionResult.Success
        assertEquals(onlyAsked, firstRead.propositions.single().grounding)
        firstRead.persist(repository, entities)

        // The next window holds msg-2 again at a different place, under a different chunk id.
        val second = window("window-2", "ctx-b", asked, loved)
        val secondRead = pipeline.processChunk(second, contextFor("ctx-b")) as ChunkPropositionResult.Success
        assertEquals(onlyAsked, secondRead.propositions.single().grounding)
        assertTrue(secondRead.revisionResults.single().isReplay, "results: ${secondRead.revisionResults}")
    }

    @Test
    fun `G5 a custom extractor's own non-UUID grounding on an ordinary chunk is kept as written`() {
        val chunk = Chunk.create(text = "Alice joined Acme Corp.", parentId = "src")
        val own = listOf("other-chunk", "x-1")

        val fact = groundedFact(chunk, "ctx-b", own)

        assertEquals(own, fact.grounding)
        assertEquals(listOf(chunk.id), fact.provenanceEntries.map { it.chunkId })
    }

    @Test
    fun `G6 a custom extractor's own non-UUID grounding on a window chunk is kept as written`() {
        val chunk = window("window-1", "ctx-b", moved, asked)
        val own = listOf("other-chunk", "x-1")

        val fact = groundedFact(chunk, "ctx-b", own)

        assertEquals(own, fact.grounding)
        assertEquals(listOf(chunk.id), fact.provenanceEntries.map { it.chunkId })
    }

    @Test
    fun `G7 an empty grounding passes through on ordinary and window chunks`() {
        val ordinary = Chunk.create(text = "Alice joined Acme Corp.", parentId = "src")
        val windowChunk = window("window-1", "ctx-b", moved, asked)

        assertEquals(emptyList<String>(), groundedFact(ordinary, "ctx-b", GroundingExtractor(emptyList(), emptyMeansChunk = false)).grounding)
        assertEquals(emptyList<String>(), groundedFact(windowChunk, "ctx-b", GroundingExtractor(emptyList(), emptyMeansChunk = false)).grounding)
    }

    @Test
    fun `G8 a custom extractor grounding on another chunk's random UUID id is kept`() {
        val other = Chunk.create(text = "Bob joined Acme Corp.", parentId = "src")
        // The premise: a chunk id is a random UUID, not the version 8 an item grounding id uses.
        assertEquals(4, java.util.UUID.fromString(other.id).version())
        val own = listOf(other.id)
        val ordinary = Chunk.create(text = "Alice joined Acme Corp.", parentId = "src")
        val windowChunk = window("window-1", "ctx-b", moved, asked)

        assertEquals(own, groundedFact(ordinary, "ctx-b", own).grounding)
        assertEquals(own, groundedFact(windowChunk, "ctx-b", own).grounding)
    }

    @Test
    fun `G9 the window's own version 8 chunk id is not a foreign item`() {
        // The analyzer gives a window chunk a version 8 UUID id, the same shape as an item id.
        val chunkId = itemId("ctx-b", "window-key")
        assertEquals(8, java.util.UUID.fromString(chunkId).version())
        val chunk = window(chunkId, "ctx-b", moved, asked)

        // A custom extractor naming the chunk itself next to its own id keeps both.
        val own = listOf(chunk.id, "receipt-42")
        assertEquals(own, groundedFact(chunk, "ctx-b", own).grounding)

        // A grounding whose only version 8 id is the chunk id passes straight through.
        assertEquals(listOf(chunk.id), groundedFact(chunk, "ctx-b", listOf(chunk.id)).grounding)

        // An item id from somewhere else next to the chunk id is kept as written too.
        val stranger = itemId("ctx-b", "msg-9")
        assertEquals(listOf(chunk.id, stranger), groundedFact(chunk, "ctx-b", listOf(chunk.id, stranger)).grounding)

        // The window's own item ids are still kept.
        val items = listOf(itemId("ctx-b", "msg-1"), itemId("ctx-b", "msg-2"))
        assertEquals(items, groundedFact(chunk, "ctx-b", items).grounding)
    }

    @Test
    fun `G10 a custom extractor naming an earlier window's chunk id keeps its grounding as written`() {
        // Both are real DICE window chunks, whose ids are version 8 UUIDs like an item id.
        val earlier = window("window-a", "ctx-b", moved, asked)
        val current = window("window-b", "ctx-b", asked, loved)
        assertEquals(8, java.util.UUID.fromString(earlier.id).version())
        val own = listOf(current.id, earlier.id, "receipt-42")

        val fact = groundedFact(current, "ctx-b", own)

        assertEquals(own, fact.grounding)
        assertEquals(listOf(current.id), fact.provenanceEntries.map { it.chunkId })
    }

    /** A real LLM extractor whose model call answers with [statements]. */
    private fun llmExtractor(vararg statements: SuggestedProposition): LlmPropositionExtractor {
        val ai = mockk<Ai>()
        val runner = mockk<PromptRunner>()
        val creating = mockk<PromptRunner.Creating<PropositionsResult>>()
        every { ai.withLlm(any<LlmOptions>()) } returns runner
        every { runner.withId(any()) } returns runner
        every { runner.creating(PropositionsResult::class.java) } returns creating
        every { creating.withExamples(any<Iterable<CreationExample<PropositionsResult>>>()) } returns creating
        every { creating.fromTemplate(any(), any()) } returns PropositionsResult(statements.toList())
        return LlmPropositionExtractor.withLlm(LlmOptions()).withAi(ai)
    }

    @Test
    fun `G11 a delegating extractor's own UUID grounding on an ordinary chunk gets the chunk id, as on main`() {
        val llm = llmExtractor()
        val delegating = object : PropositionExtractor by llm {
            override fun extract(chunk: Chunk, context: SourceAnalysisContext) = SuggestedPropositions(
                chunk.id,
                listOf(
                    SuggestedProposition(
                        text = "The user lives in Lisbon",
                        confidence = 0.9,
                        grounding = listOf("550e8400-e29b-41d4-a716-446655440000"),
                    ),
                ),
            )
        }
        val chunk = Chunk.create(text = "I moved to Lisbon.", parentId = "src", id = "document-7")

        val fact = groundedFact(chunk, "ctx-b", delegating)

        assertEquals(listOf("document-7"), fact.grounding)
        assertEquals(listOf("document-7"), fact.provenanceEntries.map { it.chunkId })
    }

    @Test
    fun `G12 suggestions the LLM extractor mapped in one context and resolved in another get the chunk id`() {
        val chunk = window("window-1", "ctx-a", moved, asked)
        val llm = llmExtractor(SuggestedProposition(text = "The user lives in Lisbon", confidence = 0.9, grounding = listOf("1")))
        val extractsInA = object : PropositionExtractor by llm {
            override fun extract(chunk: Chunk, context: SourceAnalysisContext) = llm.extract(chunk, contextFor("ctx-a"))
        }
        assertEquals(listOf(itemId("ctx-a", "msg-1")), extractsInA.extract(chunk, contextFor("ctx-b")).propositions.single().grounding)

        val fact = groundedFact(chunk, "ctx-b", extractsInA)

        assertEquals(listOf(chunk.id), fact.grounding)
        assertEquals(listOf(chunk.id), fact.provenanceEntries.map { it.chunkId })
    }

    @Test
    fun `G13 the labelled path keeps this window's item ids end to end, even when a mention is dropped`() {
        val chunk = window("window-1", "ctx-b", moved, asked)
        val llm = llmExtractor(
            SuggestedProposition(text = aliceMetBob, mentions = listOf(alice, carol), confidence = 0.9, grounding = listOf("2", "1")),
        )
        val own = listOf(itemId("ctx-b", "msg-2"), itemId("ctx-b", "msg-1"))

        val result = PropositionPipeline.withExtractor(llm)
            .withUngroundedMentions(UngroundedMentionHandling.DROP)
            .processChunk(chunk, contextFor("ctx-b")) as ChunkPropositionResult.Success
        val fact = result.propositions.single()

        assertEquals(listOf("Alice"), fact.mentions.map { it.span })
        assertEquals(own, fact.grounding)
        assertEquals(own, fact.provenanceEntries.map { it.chunkId })
    }

    private fun inMemoryRepo(): PropositionRepository = object : PropositionRepository {
        private val store = mutableMapOf<String, Proposition>()
        override val luceneSyntaxNotes: String = "test"
        override fun save(proposition: Proposition): Proposition { store[proposition.id] = proposition; return proposition }
        override fun findById(id: String): Proposition? = store[id]
        override fun findByEntity(entityIdentifier: com.embabel.agent.rag.service.RetrievableIdentifier): List<Proposition> = emptyList()
        override fun findSimilarWithScores(textSimilaritySearchRequest: com.embabel.common.core.types.TextSimilaritySearchRequest) = emptyList<com.embabel.common.core.types.SimilarityResult<Proposition>>()
        override fun findByStatus(status: PropositionStatus): List<Proposition> = emptyList()
        override fun findByGrounding(chunkId: String): List<Proposition> = emptyList()
        override fun findByMinLevel(minLevel: Int): List<Proposition> = emptyList()
        override fun findAll(): List<Proposition> = store.values.toList()
        override fun delete(id: String): Boolean = store.remove(id) != null
        override fun count(): Int = store.size
    }
}
