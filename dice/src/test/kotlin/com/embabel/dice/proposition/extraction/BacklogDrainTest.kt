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
import com.embabel.dice.incremental.AnalysisBookmark
import com.embabel.dice.incremental.BookmarkKey
import com.embabel.dice.incremental.ChunkHistoryStore
import com.embabel.dice.incremental.HashKey
import com.embabel.dice.incremental.InMemoryChunkHistoryStore
import com.embabel.dice.incremental.IncrementalSource
import com.embabel.dice.incremental.ProcessedChunkRecord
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
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock

/**
 * One event reads whole batches of new items, up to the bound of about `windowSize -
 * overlapSize` new items, not just the first batch.
 *
 * Each batch is a fixed number of items (the trigger interval), so when more than a batch arrives
 * per event, or a long backlog is already there, a single read per event would leave the bookmark
 * further behind every time. Between batches the event hands the lock over when another caller
 * is waiting, so a waiting caller does not sit through a whole backlog. These tests feed the
 * extractor through its public entry point and check where the bookmark ends up and that no
 * message's fact is stored twice.
 */
class BacklogDrainTest {

    private val tenant = ContextId("drain-tenant")
    private val sourceId = "drain-source"

    /**
     * An in-memory repository that counts saves per proposition id. It can fail one save by its
     * number, and fail every save of a fact whose message number [failingFact] picks.
     */
    private class CountingRepository(
        private val failingSave: Int? = null,
        private val afterSave: () -> Unit = {},
        private val failingFact: (Int) -> Boolean = { false },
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
            if (failingFact(proposition.id.removePrefix("fact-").toInt())) {
                throw IllegalStateException("fact rejected")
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

    /**
     * A history store inside a host transaction: records are staged until [commit] and dropped on
     * [rollback], and reads see the staged ones first.
     */
    private class TransactionalHistory : ChunkHistoryStore {
        val committed = InMemoryChunkHistoryStore()
        private var staged = mutableListOf<ProcessedChunkRecord>()

        override fun getLastBookmark(key: BookmarkKey): AnalysisBookmark? =
            staged.lastOrNull { it.bookmarkKey == key }
                ?.let { AnalysisBookmark(it.sourceId, it.endIndex, it.processedAt) }
                ?: committed.getLastBookmark(key)

        override fun isProcessed(key: HashKey) = staged.any { it.hashKey == key } || committed.isProcessed(key)

        override fun recordProcessed(record: ProcessedChunkRecord) {
            staged.add(record)
        }

        fun commit() {
            staged.forEach { committed.recordProcessed(it) }
            staged = mutableListOf()
        }

        fun rollback() {
            staged = mutableListOf()
        }
    }

    /** A history store whose first bookmark read after a window is recorded fails once. */
    private class FlakyReadAfterRecordHistory : ChunkHistoryStore {
        val delegate = InMemoryChunkHistoryStore()
        private var armed = false

        override fun getLastBookmark(key: BookmarkKey): AnalysisBookmark? {
            if (armed) {
                armed = false
                throw IllegalStateException("transient read failure")
            }
            return delegate.getLastBookmark(key)
        }

        override fun isProcessed(key: HashKey) = delegate.isProcessed(key)

        override fun recordProcessed(record: ProcessedChunkRecord) {
            delegate.recordProcessed(record)
            armed = true
        }
    }

    private class Harness(
        val extraction: IncrementalPropositionExtraction,
        val repository: CountingRepository,
        val history: ChunkHistoryStore,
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
        history: ChunkHistoryStore = InMemoryChunkHistoryStore(),
        onChunk: (Chunk) -> Unit = {},
    ): Harness {
        val analysed = CopyOnWriteArrayList<Pair<String, Int>>()
        val pipeline = mockk<PropositionPipeline>()
        // One fact per message in the batch, named after the message, so a fact stored twice shows.
        every { pipeline.processChunk(any(), any()) } answers {
            val chunk = firstArg<Chunk>()
            onChunk(chunk)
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

    private fun Harness.bookmarkEnd(source: String = sourceId) =
        history.getLastBookmark(BookmarkKey(tenant, source))?.endIndex

    /** Waits until another thread is queued for the extractor's lock, which is private. */
    private fun IncrementalPropositionExtraction.awaitQueuedForLock() {
        val lock = IncrementalPropositionExtraction::class.java.getDeclaredField("extractionLock").let {
            it.isAccessible = true
            it.get(this) as ReentrantLock
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(LATCH_SECONDS)
        while (!lock.hasQueuedThreads()) {
            check(System.nanoTime() < deadline) { "no thread queued for the extraction lock" }
            Thread.sleep(5)
        }
    }

    /** Sets how long a direct call waits for the lock, which is private so a test sets it this way. */
    private fun IncrementalPropositionExtraction.waitForLockAtMost(millis: Long) {
        IncrementalPropositionExtraction::class.java.getDeclaredField("directCallLockWaitMillis").apply {
            isAccessible = true
            setLong(this@waitForLockAtMost, millis)
        }
    }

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

    @Test
    fun `with nobody waiting for the lock one event reads whole batches covering windowSize minus overlapSize`() {
        // The default window: 20 items, 2 of context, a batch of 4, so ceil(18 / 4) = 5 batches.
        val harness = harness(windowSize = 20, overlapSize = 2, triggerInterval = 4)
        val source = GrowingSource(sourceId)
        source.add(40)

        harness.extraction.extractPropositions(event(source))

        assertThat(harness.analysed.map { it.second }).containsExactly(0, 4, 8, 12, 16)
        assertThat(harness.bookmarkEnd()).isEqualTo(20)

        // The rest of the backlog waits for the next events on that source.
        harness.extraction.extractPropositions(event(source))
        assertThat(harness.bookmarkEnd()).isEqualTo(40)
        harness.assertEveryFactStoredOnce(40)
    }

    @Test
    fun `with nobody waiting for the lock a trigger of one reads eighteen batches per event`() {
        val harness = harness(windowSize = 20, overlapSize = 2, triggerInterval = 1)
        val source = GrowingSource(sourceId)
        source.add(40)

        harness.extraction.extractPropositions(event(source))

        assertThat(harness.analysed).hasSize(18)
        assertThat(harness.bookmarkEnd()).isEqualTo(18)
    }

    @Test
    fun `at the default window a backlog hands the lock to another source's direct call after one batch`() {
        assertHandsOverAfterOneBatch(triggerInterval = 4, laterEventEnd = 24)
    }

    @Test
    fun `with a trigger of one a backlog hands the lock to another source's direct call after one batch`() {
        assertHandsOverAfterOneBatch(triggerInterval = 1, laterEventEnd = 19)
    }

    /**
     * Source `a` has a 40-item backlog. A direct call for source `b` is queued for the lock while
     * a's first batch runs. Latches order the threads, so nothing here depends on how fast the
     * machine is.
     *
     * @param triggerInterval The batch size, with the default window of 20 and overlap of 2.
     * @param laterEventEnd Where a's bookmark ends after one more event with nobody waiting.
     */
    private fun assertHandsOverAfterOneBatch(triggerInterval: Int, laterEventEnd: Int) {
        val callsOnA = AtomicInteger()
        val firstBatchRunning = CountDownLatch(1)
        val releaseFirstBatch = CountDownLatch(1)
        val directCallDone = CountDownLatch(1)
        val harness = harness(
            windowSize = 20,
            overlapSize = 2,
            triggerInterval = triggerInterval,
            onChunk = { chunk ->
                if (chunk.metadata["source_id"] == "a") {
                    when (callsOnA.incrementAndGet()) {
                        // a's first batch waits here until b is queued for the lock.
                        1 -> {
                            firstBatchRunning.countDown()
                            releaseFirstBatch.await(LATCH_SECONDS, TimeUnit.SECONDS)
                        }
                        // A second batch in the same event would hold the lock until b gave up, so
                        // b's call would fail.
                        2 -> directCallDone.await(LATCH_SECONDS, TimeUnit.SECONDS)
                    }
                }
            },
        )
        // Far longer than one batch takes. A passing run never comes near it.
        harness.extraction.waitForLockAtMost(10_000)
        val a = GrowingSource("a").apply { add(40) }
        val b = GrowingSource("b").apply { add(4) }

        val drainFailure = AtomicReference<Throwable>()
        val drain = Thread {
            try {
                harness.extraction.extractPropositions(event(a))
            } catch (e: Throwable) {
                drainFailure.set(e)
            }
        }
        val directFailure = AtomicReference<Throwable>()
        val direct = Thread {
            try {
                harness.extraction.extractPropositions(event(b))
            } catch (e: Throwable) {
                directFailure.set(e)
            } finally {
                directCallDone.countDown()
            }
        }
        drain.start()
        try {
            assertThat(firstBatchRunning.await(LATCH_SECONDS, TimeUnit.SECONDS)).isTrue()
            direct.start()
            harness.extraction.awaitQueuedForLock()
            releaseFirstBatch.countDown()
        } finally {
            releaseFirstBatch.countDown()
            direct.join(30_000)
            drain.join(30_000)
        }

        assertThat(directFailure.get()).isNull()
        assertThat(drainFailure.get()).isNull()
        assertThat(callsOnA.get()).isEqualTo(1)
        assertThat(harness.bookmarkEnd("a")).isEqualTo(triggerInterval)
        assertThat(harness.bookmarkEnd("b")).isEqualTo(4)

        // A later event, with nobody waiting, carries on with a's backlog.
        harness.extraction.extractPropositions(event(a))
        assertThat(harness.bookmarkEnd("a")).isEqualTo(laterEventEnd)
    }

    @Test
    fun `inside a host transaction a failing batch beyond the bound does not undo the batches before it`() {
        val history = TransactionalHistory()
        val harness = harness(
            windowSize = 20,
            overlapSize = 2,
            triggerInterval = 4,
            // Every fact from message 20 on is rejected, so batch six always fails at its store step.
            repository = CountingRepository(failingFact = { it >= 20 }),
            history = history,
        )
        val source = GrowingSource(sourceId)
        source.add(28)

        repeat(3) {
            try {
                harness.extraction.extractPropositions(event(source))
                history.commit()
            } catch (e: Exception) {
                history.rollback()
            }
        }

        // The first event read its five batches and committed them. Each retry pays for one batch.
        assertThat(history.committed.getLastBookmark(BookmarkKey(tenant, sourceId))?.endIndex).isEqualTo(20)
        assertThat(harness.analysed.map { it.second }).containsExactly(0, 4, 8, 12, 16, 20, 20)
    }

    @Test
    fun `a transient bookmark read failure after a recorded batch does not fail the event`() {
        val history = FlakyReadAfterRecordHistory()
        val harness = harness(windowSize = 20, overlapSize = 2, triggerInterval = 4, history = history)
        val source = GrowingSource(sourceId)
        source.add(8)

        assertThatCode { harness.extraction.extractPropositions(event(source)) }.doesNotThrowAnyException()
        // The batch that was stored and recorded counts. The drain stopped at the failed read.
        assertThat(history.delegate.getLastBookmark(BookmarkKey(tenant, sourceId))?.endIndex).isEqualTo(4)

        harness.extraction.extractPropositions(event(source))
        assertThat(history.delegate.getLastBookmark(BookmarkKey(tenant, sourceId))?.endIndex).isEqualTo(8)
        harness.assertEveryFactStoredOnce(8)
    }

    @Test
    fun `a window of 10 with overlap 2 and trigger 6 keeps up with eight new messages per event`() {
        // One event may read ceil(8 / 6) = 2 batches, as many new items as one window read before.
        val harness = harness(windowSize = 10, overlapSize = 2, triggerInterval = 6)
        val source = GrowingSource(sourceId)

        repeat(12) {
            source.add(8)
            harness.extraction.extractPropositions(event(source))
        }

        assertThat(source.size).isEqualTo(96)
        assertThat(harness.bookmarkEnd()).isEqualTo(96)
        harness.assertEveryFactStoredOnce(96)
    }

    private companion object {
        /** How long a latch waits before the test gives up. Only reached when something is broken. */
        const val LATCH_SECONDS = 30L
    }
}
