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

import com.embabel.agent.core.ContextId
import com.embabel.agent.core.DataDictionary
import com.embabel.agent.rag.model.Chunk
import com.embabel.agent.rag.model.NamedEntity
import com.embabel.agent.rag.service.NamedEntityDataRepository
import com.embabel.chat.Message
import com.embabel.chat.UserMessage
import com.embabel.dice.common.EntityResolver
import com.embabel.dice.common.Relations
import com.embabel.dice.common.Resolutions
import com.embabel.dice.common.SourceAnalysisRequestEvent
import com.embabel.dice.common.SuggestedEntityResolution
import com.embabel.dice.incremental.BookmarkKey
import com.embabel.dice.incremental.InMemoryChunkHistoryStore
import com.embabel.dice.incremental.IncrementalSource
import com.embabel.dice.pipeline.ChunkPropositionResult
import com.embabel.dice.pipeline.PropositionPipeline
import com.embabel.dice.projection.graph.GraphProjectionService
import com.embabel.dice.projection.graph.ProjectedRelationship
import com.embabel.dice.projection.graph.RelationshipPersistenceResult
import com.embabel.dice.proposition.EntityMention
import com.embabel.dice.proposition.MentionRole
import com.embabel.dice.proposition.ProjectionResults
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.PropositionPersistenceResult
import com.embabel.dice.proposition.PropositionRepository
import com.embabel.dice.proposition.SuggestedPropositions
import com.embabel.dice.proposition.store.InMemoryPropositionRepository
import io.mockk.every
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * One event reads every full batch of new items that is waiting, not just the first one.
 *
 * Each batch is a fixed number of items (the trigger interval), so when more than a batch arrives
 * per event, or a long backlog is already there, a single read per event would leave the bookmark
 * further behind every time. These tests feed the extractor through its public entry point and
 * check where the bookmark ends up and that no message's fact is stored twice.
 */
class BacklogDrainTest {

    private val tenant = ContextId("drain-tenant")
    private val sourceId = "drain-source"

    /** An in-memory repository that counts saves per proposition id and can fail one save. */
    private class CountingRepository(
        private val failingSave: Int? = null,
        private val afterSave: () -> Unit = {},
        private val delegate: PropositionRepository = InMemoryPropositionRepository(),
    ) : PropositionRepository by delegate {

        val savesById = ConcurrentHashMap<String, AtomicInteger>()
        private val saves = AtomicInteger()
        private var failed = false

        override fun save(proposition: Proposition): Proposition {
            val number = saves.incrementAndGet()
            if (number == failingSave && !failed) {
                failed = true
                throw IllegalStateException("store is down")
            }
            savesById.computeIfAbsent(proposition.id) { AtomicInteger() }.incrementAndGet()
            return delegate.save(proposition).also { afterSave() }
        }

        override fun saveAll(propositions: Collection<Proposition>) {
            propositions.forEach { save(it) }
        }

        override fun saveAllReturningCanonical(
            propositions: Collection<Proposition>,
        ): PropositionPersistenceResult {
            val inputs = propositions.toList()
            return PropositionPersistenceResult.of(inputs, inputs.map { save(it) })
        }
    }

    /** A conversation that grows: message `i` says `msg-i`. */
    private class GrowingSource(override val id: String) : IncrementalSource<Message> {
        private val items = mutableListOf<Message>()

        override val size: Int get() = items.size

        override fun getItems(start: Int, end: Int): List<Message> = items.subList(start, end).toList()

        fun add(count: Int) {
            repeat(count) { items.add(UserMessage("msg-${items.size}")) }
        }
    }

    private class Harness(
        val extraction: IncrementalPropositionExtraction,
        val repository: CountingRepository,
        val history: InMemoryChunkHistoryStore,
        /** The id and first new item of every batch the extractor was asked to analyse, in order. */
        val analysed: MutableList<Pair<String, Int>>,
    )

    private fun user(): NamedEntity = mockk<NamedEntity>(relaxed = true).also {
        every { it.id } returns tenant.value
        every { it.name } returns "Alice"
    }

    private fun harness(
        windowSize: Int,
        overlapSize: Int,
        triggerInterval: Int,
        repository: CountingRepository = CountingRepository(),
    ): Harness {
        val analysed = mutableListOf<Pair<String, Int>>()
        val pipeline = mockk<PropositionPipeline>()
        // One fact per message in the batch, named after the message, so a fact stored twice shows.
        every { pipeline.processChunk(any(), any()) } answers {
            val chunk = firstArg<Chunk>()
            analysed.add(chunk.id to (chunk.metadata["start_index"] as Int))
            val facts = Regex("msg-(\\d+)").findAll(chunk.text).map { match ->
                Proposition(
                    id = "fact-${match.groupValues[1]}",
                    contextId = tenant,
                    text = "Alice said ${match.value}",
                    mentions = listOf(
                        EntityMention(span = "Alice", type = "Person", resolvedId = "e-alice", role = MentionRole.SUBJECT),
                    ),
                    confidence = 0.9,
                    grounding = listOf(chunk.id),
                )
            }.toList()
            ChunkPropositionResult.Success(
                chunkId = chunk.id,
                suggestedPropositions = SuggestedPropositions(chunk.id, emptyList()),
                entityResolutions = Resolutions<SuggestedEntityResolution>(setOf(chunk.id), emptyList()),
                propositions = facts,
            )
        }

        val projection = mockk<GraphProjectionService>()
        every { projection.projectAndPersist(any()) } answers {
            ProjectionResults<ProjectedRelationship>(emptyList()) to
                RelationshipPersistenceResult(persistedCount = 0, failedCount = 0)
        }

        val history = InMemoryChunkHistoryStore()
        val extraction = IncrementalPropositionExtraction(
            propositionPipeline = pipeline,
            chunkHistoryStore = history,
            dataDictionary = DataDictionary.fromClasses("drain"),
            relations = Relations.empty(),
            propositionRepository = repository,
            entityRepository = mockk<NamedEntityDataRepository>(relaxed = true),
            entityResolver = mockk<EntityResolver>(relaxed = true),
            graphProjectionService = projection,
            properties = PropositionExtractionProperties(
                windowSize = windowSize,
                overlapSize = overlapSize,
                triggerInterval = triggerInterval,
            ),
        )
        return Harness(extraction, repository, history, analysed)
    }

    private fun event(source: IncrementalSource<Message>): SourceAnalysisRequestEvent =
        object : SourceAnalysisRequestEvent(this, user()) {
            override fun incrementalSource(): IncrementalSource<Message> = source
        }

    private fun Harness.bookmarkEnd() = history.getLastBookmark(BookmarkKey(tenant, sourceId))?.endIndex

    private fun Harness.assertEveryFactStoredOnce(messages: Int) {
        assertThat(repository.savesById.keys).hasSize(messages)
        assertThat(repository.savesById.values.map { it.get() }).allMatch { it == 1 }
    }

    @Test
    fun `two messages per event with a trigger interval of one keep the bookmark at the end`() {
        val harness = harness(windowSize = 20, overlapSize = 2, triggerInterval = 1)
        val source = GrowingSource(sourceId)

        repeat(50) {
            source.add(2)
            harness.extraction.extractPropositions(event(source))
        }

        assertThat(source.size).isEqualTo(100)
        assertThat(harness.bookmarkEnd()).isEqualTo(100)
        harness.assertEveryFactStoredOnce(100)
    }

    @Test
    fun `an eighteen message backlog is read in full batches and the leftover waits for the next event`() {
        // The default window: 20 items, 2 of context, a batch of 4.
        val harness = harness(windowSize = 20, overlapSize = 2, triggerInterval = 4)
        val source = GrowingSource(sourceId)
        source.add(18)

        harness.extraction.extractPropositions(event(source))

        assertThat(harness.bookmarkEnd()).isEqualTo(16)
        assertThat(harness.analysed.map { it.second }).containsExactly(0, 4, 8, 12)
        harness.assertEveryFactStoredOnce(16)

        source.add(2)
        harness.extraction.extractPropositions(event(source))

        assertThat(harness.bookmarkEnd()).isEqualTo(20)
        assertThat(harness.analysed.map { it.second }).containsExactly(0, 4, 8, 12, 16)
        harness.assertEveryFactStoredOnce(20)
    }

    @Test
    fun `a store failure in the middle of a drain keeps the earlier batch and the retry resumes at the failed one`() {
        // Saves 1 to 4 are the first batch of four facts, so save 5 is the first one of batch two.
        val harness = harness(
            windowSize = 20,
            overlapSize = 2,
            triggerInterval = 4,
            repository = CountingRepository(failingSave = 5),
        )
        val source = GrowingSource(sourceId)
        source.add(12)

        assertThatThrownBy { harness.extraction.extractPropositions(event(source)) }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessage("store is down")
        assertThat(harness.bookmarkEnd()).isEqualTo(4)
        assertThat(harness.repository.savesById.keys).hasSize(4)

        // The source grew while the failure was pending. The retry still resumes at batch two.
        source.add(2)
        harness.extraction.extractPropositions(event(source))

        assertThat(harness.bookmarkEnd()).isEqualTo(12)
        // Batch two was analysed twice, under one chunk id, and batch three once.
        val ids = harness.analysed.map { it.first }
        assertThat(harness.analysed.map { it.second }).containsExactly(0, 4, 4, 8)
        assertThat(ids[1]).isEqualTo(ids[2])
        assertThat(ids.distinct()).hasSize(3)
        harness.assertEveryFactStoredOnce(12)
    }

    @Test
    fun `an interrupted thread stops the drain after the batch in hand and keeps the flag set`() {
        val saved = AtomicInteger()
        val harness = harness(
            windowSize = 20,
            overlapSize = 2,
            triggerInterval = 4,
            // The first batch's last fact is the fourth save; interrupt the thread there.
            repository = CountingRepository(afterSave = {
                if (saved.incrementAndGet() == 4) Thread.currentThread().interrupt()
            }),
        )
        val source = GrowingSource(sourceId)
        source.add(12)

        try {
            harness.extraction.extractPropositions(event(source))

            assertThat(harness.bookmarkEnd()).isEqualTo(4)
            assertThat(harness.analysed.map { it.second }).containsExactly(0)
            assertThat(Thread.currentThread().isInterrupted).isTrue()
        } finally {
            Thread.interrupted()
        }
    }
}
