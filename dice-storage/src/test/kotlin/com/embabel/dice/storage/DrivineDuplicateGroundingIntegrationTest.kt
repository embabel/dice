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
package com.embabel.dice.storage

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.embabel.agent.api.common.Ai
import com.embabel.agent.core.ContextId
import com.embabel.common.ai.model.EmbeddingService
import com.embabel.common.ai.model.LlmOptions
import com.embabel.dice.proposition.EntityMention
import com.embabel.dice.proposition.MentionRole
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.revision.LlmPropositionReviser
import com.embabel.dice.proposition.revision.RevisionResult
import com.embabel.dice.provenance.ProvenanceEntry
import com.embabel.dice.provenance.UriLocator
import com.embabel.dice.storage.model.PropositionView
import org.drivine.StaleObjectException
import org.drivine.manager.PersistenceManager
import org.drivine.manager.StatelessGraphObjectManager
import org.drivine.manager.load
import org.drivine.query.QuerySpecification
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.PlatformTransactionManager
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * A proposition with a new id whose context and text match a stored one collapses onto the stored
 * node. A normal duplicate save merges both the incoming grounding ids and the incoming evidence.
 * Race recovery, after a uniqueness clash, returns the winner and merges the incoming evidence
 * only, with no incoming grounding, and only while the winner still holds the same claim.
 *
 * Not `@Transactional`: dedup commits through its own transaction template, so isolation is by
 * `clearAll()` after each test, as in [DrivinePropositionStoreIntegrationTest].
 */
@SpringBootTest(classes = [TestApplication::class])
class DrivineDuplicateGroundingIntegrationTest {

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun neo4jProperties(registry: DynamicPropertyRegistry) = Neo4jTestContainer.registerProperties(registry)

        private const val CONTEXT = "ctx-dup-grounding"
        private const val TEXT = "the same item grounded fact"
    }

    @Autowired
    private lateinit var repository: DrivinePropositionRepository

    @Autowired
    private lateinit var persistenceManager: PersistenceManager

    @Autowired
    private lateinit var graphObjectManager: StatelessGraphObjectManager

    @Autowired
    private lateinit var embeddingService: EmbeddingService

    @Autowired
    private lateinit var transactionManager: PlatformTransactionManager

    private val e1 = evidence("https://example.com/dup-grounding/one")
    private val e2 = evidence("https://example.com/dup-grounding/two")

    @AfterEach
    fun cleanUp() {
        repository.clearAll()
        persistenceManager.execute(QuerySpecification.withStatement("MATCH (s:Source) DETACH DELETE s"))
    }

    @Test
    fun `E1 a collapsed save appends the incoming grounding after the stored grounding`() {
        val (stored, incoming) = collapseSecondOntoFirst()

        val reloaded = repository.findById(stored.id)!!
        assertEquals(listOf("g1", "g2"), reloaded.grounding)
        assertEquals(setOf(e1, e2), reloaded.provenanceEntries.toSet())
        assertEquals(2, reloaded.provenanceEntries.size)
        assertNull(repository.findById(incoming.id), "the incoming id is not stored")
    }

    @Test
    fun `E2 findByGrounding finds the stored node by either grounding id`() {
        val (stored, _) = collapseSecondOntoFirst()

        assertEquals(listOf(stored.id), repository.findByGrounding("g1").map { it.id })
        assertEquals(listOf(stored.id), repository.findByGrounding("g2").map { it.id })
    }

    @Test
    fun `E3 a collapsed save with nothing new writes nothing`() {
        val (stored, _) = collapseSecondOntoFirst()
        val before = repository.findById(stored.id)!!
        val stampBefore = stampOf(stored.id)

        repository.save(prop(grounding = listOf("g1"), provenance = listOf(e1)))

        val after = repository.findById(stored.id)!!
        assertEquals(before.grounding, after.grounding)
        assertEquals(before.provenanceEntries.toSet(), after.provenanceEntries.toSet())
        assertEquals(before.metadataRevised, after.metadataRevised)
        assertEquals(stampBefore, stampOf(stored.id), "the node's stamp moves on any write")
        assertEquals(1, nodesWithText())
    }

    @Test
    fun `E4 a collapsed save that adds only a grounding id is not skipped`() {
        val (stored, _) = collapseSecondOntoFirst()

        repository.save(prop(grounding = listOf("g3"), provenance = listOf(e1)))

        val reloaded = repository.findById(stored.id)!!
        assertEquals(listOf("g1", "g2", "g3"), reloaded.grounding)
        assertEquals(setOf(e1, e2), reloaded.provenanceEntries.toSet())
        assertEquals(listOf(stored.id), repository.findByGrounding("g3").map { it.id })
    }

    @Test
    fun `E5 a collapsed save leaves one evidence edge per entry and the mention edges as they were`() {
        val stored = repository.save(prop(grounding = listOf("g1"), provenance = listOf(e1)))
        val mentionsBefore = edgeCount(stored.id, "HAS_MENTION")
        assertEquals(1L, mentionsBefore)

        val incoming = prop(grounding = listOf("g2"), provenance = listOf(e2))
        assertEquals(stored.id, repository.save(incoming).id)

        assertEquals(2L, edgeCount(stored.id, "DERIVED_FROM"))
        assertEquals(mentionsBefore, edgeCount(stored.id, "HAS_MENTION"))
        assertEquals(1, nodesWithText())
        assertEquals(0L, nodesWithId(incoming.id), "the incoming id has no node")
    }

    @Test
    fun `E6 revising the incoming fact again against the collapsed node is a replay`() {
        val (stored, _) = collapseSecondOntoFirst()
        val before = repository.findById(stored.id)!!
        val reviser = LlmPropositionReviser(llmOptions = LlmOptions(), ai = unusedAi())

        val results = reviser.reviseAll(listOf(prop(grounding = listOf("g2"), provenance = listOf(e2))), repository)

        val result = results.single()
        assertTrue(result is RevisionResult.Merged, "an exact text match merges; got $result")
        assertTrue(result.isReplay, "the stored node already holds g2 and e2; got $result")
        val revised = (result as RevisionResult.Merged).revised
        assertEquals(before.reinforceCount, revised.reinforceCount)
        assertEquals(before.confidence, revised.confidence)
    }

    @Test
    fun `E7 a save of the stored id overwrites grounding with the incoming list`() {
        val (stored, _) = collapseSecondOntoFirst()
        val current = repository.findById(stored.id)!!

        repository.save(current.copy(grounding = listOf("g1")))

        assertEquals(listOf("g1"), repository.findById(stored.id)!!.grounding)
    }

    @Test
    fun `E8 racing inserts of one fact from 8 writers all return the one winner`() = racingInserts(8)

    @Test
    fun `E8 racing inserts of one fact from 80 writers all return the one winner`() = racingInserts(80)

    /**
     * Each writer is its own repository instance, so each holds its own lock stripes, as separate
     * application instances do. Writers then meet at the `(contextId, text)` constraint, and a loser
     * recovers by returning the winner with its evidence added, as main does. Its grounding is not
     * added: only a duplicate found before the write gets that. A save refused because the winner
     * kept changing under it is the caller's to retry, and the test retries it.
     */
    private fun racingInserts(writers: Int) {
        val logger = LoggerFactory.getLogger(DrivinePropositionRepository::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        val previousLevel = logger.level
        val previousAdditive = logger.isAdditive
        logger.level = Level.DEBUG
        logger.isAdditive = false
        logger.addAppender(appender)
        val retries = AtomicInteger()
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(writers)
        var returnedIds: List<String> = emptyList()
        val incoming = (0 until writers).map { i ->
            prop(grounding = listOf("g$i"), provenance = listOf(evidence("https://example.com/dup-grounding/race/$i")))
        }
        try {
            val saves = incoming.map { proposition ->
                val writer = DrivinePropositionRepository(
                    graphObjectManager, persistenceManager, embeddingService, transactionManager,
                )
                executor.submit<String> {
                    assertTrue(start.await(30, TimeUnit.SECONDS), "every writer must start together")
                    var attempt = 0
                    var savedId: String? = null
                    while (savedId == null) {
                        try {
                            savedId = writer.save(proposition).id
                        } catch (e: RuntimeException) {
                            attempt++
                            if (attempt >= 10) throw e
                            retries.incrementAndGet()
                        }
                    }
                    savedId
                }
            }
            start.countDown()
            returnedIds = saves.map { it.get(180, TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
            logger.detachAppender(appender)
            logger.level = previousLevel
            logger.isAdditive = previousAdditive
        }
        val raceRecoveries = appender.list.count { it.formattedMessage.startsWith("Dedup constraint hit") }
        println("E8 writers=$writers raceRecoveries=$raceRecoveries retriedSaves=${retries.get()}")

        assertEquals(1, nodesWithText(), "exactly one node holds the text")
        val survivor = repository.findById(idOfNodeWithText())!!
        assertEquals(List(writers) { survivor.id }, returnedIds, "every writer gets the winner back")
        assertEquals(incoming.flatMap { it.provenanceEntries }.toSet(), survivor.provenanceEntries.toSet())
        assertTrue(survivor.grounding.isNotEmpty(), "the winner keeps its own grounding")
        assertEquals(survivor.grounding.distinct(), survivor.grounding)
        assertTrue((0 until writers).map { "g$it" }.containsAll(survivor.grounding), "got ${survivor.grounding}")
    }

    @Test
    fun `E9 a duplicate whose text was rewritten before the merge reload gets none of the incoming grounding`() =
        rewrittenBeforeReload(staleFirst = false)

    @Test
    fun `E9 a duplicate whose text was rewritten before the retry reload gets none of the incoming grounding`() =
        rewrittenBeforeReload(staleFirst = true)

    /**
     * Writer A finds S as the same-text duplicate of an incoming proposition that brings only a new
     * grounding id. A pauses just before it loads S again to merge, and writer B, on its own thread
     * and repository, rewrites S's text and commits. The grounding belongs to the old text, so it
     * must not land on the rewritten claim.
     *
     * With [staleFirst], A's first checked save is refused first: a third writer adds a grounding id
     * to S while A embeds, and the rewrite comes before the retry's load. A refused save leaves S
     * locked by A's transaction until it ends, so no other transaction can commit a rewrite there.
     * The rewrite is made inside A's transaction instead, the only way that load can see new text.
     */
    private fun rewrittenBeforeReload(staleFirst: Boolean) {
        val alice = "Alice works at Acme"
        val bob = "Bob left Acme"
        val stored = repository.save(prop(grounding = listOf("g1"), provenance = listOf(e1), text = alice))
        val other = DrivinePropositionRepository(graphObjectManager, persistenceManager, embeddingService, transactionManager)
        val executor = Executors.newSingleThreadExecutor()
        // Commits on another thread: on A's thread the save would join A's open transaction.
        fun commitElsewhere(change: (Proposition) -> Proposition) {
            executor.submit { other.save(change(other.findById(stored.id)!!)) }.get(60, TimeUnit.SECONDS)
        }
        val embeds = AtomicInteger()
        val interfering = object : EmbeddingService by embeddingService {
            override fun embed(text: String): FloatArray {
                if (staleFirst && embeds.getAndIncrement() == 0) {
                    commitElsewhere { it.copy(grounding = it.grounding + "g9") }
                }
                return embeddingService.embed(text)
            }
        }
        val writerA = DrivinePropositionRepository(graphObjectManager, persistenceManager, interfering, transactionManager)
        val loads = AtomicInteger()
        val rewriteOnLoad = if (staleFirst) 2 else 1
        writerA.beforeCheckedLoad = {
            if (loads.incrementAndGet() == rewriteOnLoad) {
                if (staleFirst) {
                    // The bean joins the transaction open on this thread, which is A's.
                    repository.save(repository.findById(stored.id)!!.copy(text = bob))
                } else {
                    commitElsewhere { it.copy(text = bob) }
                }
            }
        }
        try {
            writerA.save(prop(grounding = listOf("g2"), provenance = listOf(e1), text = alice))
        } finally {
            executor.shutdownNow()
        }

        assertTrue(loads.get() >= rewriteOnLoad, "the merge must reach the paused load; loads=${loads.get()}")
        val rewritten = repository.findById(stored.id)!!
        assertEquals(bob, rewritten.text)
        assertTrue("g2" !in rewritten.grounding, "the rewritten claim must not hold g2; got ${rewritten.grounding}")
        assertEquals(emptyList<Proposition>(), repository.findByGrounding("g2").filter { it.text == bob })
        assertEquals(1, nodesWithText(alice), "exactly one node holds the original text")
        assertTrue("g2" in repository.findById(idOfNodeWithText(alice))!!.grounding)
    }

    /**
     * B tries to take A's text. That is an update of B, and the `(contextId, text)` constraint
     * refuses it. As on main, the race recovery answers with A, the proposition that holds the text,
     * and B's grounding is not handed to A.
     */
    @Test
    fun `E10 a refused text update of one proposition returns the holder and moves no grounding`() {
        val alice = "Alice works at Acme"
        val bob = "Bob works at Acme"
        val a = repository.save(prop(grounding = listOf("g1"), provenance = emptyList(), text = alice))
        val b = repository.save(prop(grounding = listOf("g2"), provenance = emptyList(), text = bob))
        val stampOfA = stampOf(a.id)
        val stampOfB = stampOf(b.id)

        val returned = repository.save(b.copy(text = alice))

        assertEquals(a.id, returned.id, "the recovery answers with the proposition that holds the text")
        val storedA = repository.findById(a.id)!!
        assertEquals(listOf("g1"), storedA.grounding)
        assertEquals(alice, storedA.text)
        assertEquals(stampOfA, stampOf(a.id), "nothing was written to A")
        val storedB = repository.findById(b.id)!!
        assertEquals(bob, storedB.text)
        assertEquals(listOf("g2"), storedB.grounding)
        assertEquals(stampOfB, stampOf(b.id), "nothing was written to B")
        assertEquals(1, nodesWithText(alice))
        assertEquals(1, nodesWithText(bob))
    }

    /**
     * Writer A finds the stored fact and sees g2 and e2 as new. Just before A loads it again to
     * write, another writer adds both and commits. A may still write once more (a known limit: the
     * write is redundant, not wrong), but the stored fact ends with the union and nothing doubled.
     */
    @Test
    fun `E11 a checked reload that already holds the incoming grounding and evidence keeps the union`() {
        val stored = repository.save(prop(grounding = listOf("g1"), provenance = listOf(e1)))
        val other = DrivinePropositionRepository(graphObjectManager, persistenceManager, embeddingService, transactionManager)
        val executor = Executors.newSingleThreadExecutor()
        val writerA = DrivinePropositionRepository(graphObjectManager, persistenceManager, embeddingService, transactionManager)
        val loads = AtomicInteger()
        writerA.beforeCheckedLoad = {
            if (loads.incrementAndGet() == 1) {
                // Commits on another thread, because on A's thread the save would join A's transaction.
                executor.submit {
                    val current = other.findById(stored.id)!!
                    other.save(current.copy(grounding = current.grounding + "g2", provenanceEntries = current.provenanceEntries + e2))
                }.get(60, TimeUnit.SECONDS)
            }
        }
        val result = try {
            writerA.save(prop(grounding = listOf("g2"), provenance = listOf(e2)))
        } finally {
            executor.shutdownNow()
        }

        assertTrue(loads.get() >= 1, "the merge must reach the paused load; loads=${loads.get()}")
        assertEquals(stored.id, result.id)
        val reloaded = repository.findById(stored.id)!!
        assertEquals(listOf("g1", "g2"), reloaded.grounding)
        assertEquals(setOf(e1, e2), reloaded.provenanceEntries.toSet())
        assertEquals(2L, edgeCount(stored.id, "DERIVED_FROM"))
        assertEquals(1, nodesWithText())
    }

    /**
     * Writer A saves P, a new id with no same-text duplicate, so A takes it for an insert. While A
     * embeds, just before its write, another writer commits two things: a proposition W that holds
     * P's text, and a proposition under P's own id with other text. A's write is now an update of
     * that id, and the constraint refuses it because W holds the text. As on main, the recovery
     * answers with W, P's grounding is not merged into W, and the proposition under P's id is left
     * alone.
     */
    @Test
    fun `E12 an insert whose id another writer creates before the write returns the winner and moves no grounding`() {
        val claimedText = "Carol works at Acme"
        val incoming = prop(grounding = listOf("g2"), provenance = emptyList(), text = TEXT)
        val other = DrivinePropositionRepository(graphObjectManager, persistenceManager, embeddingService, transactionManager)
        val executor = Executors.newSingleThreadExecutor()
        val embeds = AtomicInteger()
        var winnerId: String? = null
        val interfering = object : EmbeddingService by embeddingService {
            override fun embed(text: String): FloatArray {
                if (embeds.getAndIncrement() == 0) {
                    // Commits on another thread, because on A's thread the save would join A's transaction.
                    winnerId = executor.submit<String> {
                        other.save(incoming.copy(text = claimedText, grounding = listOf("g9")))
                        other.save(prop(grounding = listOf("g1"), provenance = emptyList(), text = TEXT)).id
                    }.get(60, TimeUnit.SECONDS)
                }
                return embeddingService.embed(text)
            }
        }
        val writerA = DrivinePropositionRepository(graphObjectManager, persistenceManager, interfering, transactionManager)

        val returned = try {
            writerA.save(incoming)
        } finally {
            executor.shutdownNow()
        }

        assertNotNull(winnerId)
        assertEquals(winnerId, returned.id, "the recovery answers with the winner")
        val winner = repository.findById(winnerId!!)!!
        assertEquals(listOf("g1"), winner.grounding, "nothing of the failed save lands on the duplicate")
        val claimed = repository.findById(incoming.id)!!
        assertEquals(claimedText, claimed.text)
        assertEquals(listOf("g9"), claimed.grounding)
        assertEquals(1, nodesWithText())
        assertEquals(emptyList<String>(), repository.findByGrounding("g2").map { it.id })
    }

    /**
     * Writer A saves P, a new id, and finds no duplicate. While A embeds, just before its write,
     * another writer commits W with the same text. A's insert loses at the constraint, and the
     * recovery answers with W as main does: P's evidence is added to W, P's grounding is not.
     */
    @Test
    fun `E13 an insert that loses the race returns the winner with the evidence and none of the grounding`() {
        val incoming = prop(grounding = listOf("g2"), provenance = listOf(e2))
        val other = DrivinePropositionRepository(graphObjectManager, persistenceManager, embeddingService, transactionManager)
        val executor = Executors.newSingleThreadExecutor()
        val embeds = AtomicInteger()
        var winnerId: String? = null
        val interfering = object : EmbeddingService by embeddingService {
            override fun embed(text: String): FloatArray {
                if (embeds.getAndIncrement() == 0) {
                    // Commits on another thread, because on A's thread the save would join A's transaction.
                    winnerId = executor.submit<String> {
                        other.save(prop(grounding = listOf("g1"), provenance = listOf(e1))).id
                    }.get(60, TimeUnit.SECONDS)
                }
                return embeddingService.embed(text)
            }
        }
        val writerA = DrivinePropositionRepository(graphObjectManager, persistenceManager, interfering, transactionManager)

        val returned = try {
            writerA.save(incoming)
        } finally {
            executor.shutdownNow()
        }

        assertNotNull(winnerId)
        assertEquals(winnerId, returned.id, "the recovery answers with the winner")
        val winner = repository.findById(winnerId!!)!!
        assertEquals(listOf("g1"), winner.grounding, "a race recovery adds no grounding")
        assertEquals(setOf(e1, e2), winner.provenanceEntries.toSet())
        assertEquals(1, nodesWithText())
        assertEquals(0L, nodesWithId(incoming.id), "the incoming id has no node")
    }

    /**
     * Writers A and B each find the stored fact W and go to merge their grounding into it. W is
     * deleted before either loads it again, so both make W again. B makes it first and commits, then
     * A makes it. A must not overwrite B's copy: it reloads W and merges into it, so W ends with the
     * grounding and evidence of both writers.
     */
    @Test
    fun `E14 two writers that both find the winner deleted each keep their grounding`() {
        val stored = repository.save(prop(grounding = listOf("g1"), provenance = listOf(e1)))
        val eA = evidence("https://example.com/dup-grounding/a")
        val eB = evidence("https://example.com/dup-grounding/b")
        val bFoundW = CountDownLatch(1)
        val releaseB = CountDownLatch(1)
        val bThread = Executors.newSingleThreadExecutor()
        val helper = Executors.newSingleThreadExecutor()
        val deleter = DrivinePropositionRepository(graphObjectManager, persistenceManager, embeddingService, transactionManager)
        val writerB = DrivinePropositionRepository(graphObjectManager, persistenceManager, embeddingService, transactionManager)
        val bLoads = AtomicInteger()
        writerB.beforeCheckedLoad = {
            if (bLoads.incrementAndGet() == 1) {
                bFoundW.countDown()
                assertTrue(releaseB.await(60, TimeUnit.SECONDS), "B is let go while A makes W again")
            }
        }
        val aLoads = AtomicInteger()
        var bResult: java.util.concurrent.Future<String>? = null
        val aEmbeds = AtomicInteger()
        val letBRecreateFirst = object : EmbeddingService by embeddingService {
            override fun embed(text: String): FloatArray {
                // A's first embed after its load found W gone is the one for its own remake of W.
                if (aLoads.get() >= 1 && aEmbeds.getAndIncrement() == 0) {
                    releaseB.countDown()
                    bResult!!.get(60, TimeUnit.SECONDS)
                }
                return embeddingService.embed(text)
            }
        }
        val writerA = DrivinePropositionRepository(graphObjectManager, persistenceManager, letBRecreateFirst, transactionManager)
        writerA.beforeCheckedLoad = {
            if (aLoads.incrementAndGet() == 1) {
                assertTrue(bFoundW.await(60, TimeUnit.SECONDS), "B must have found W first")
                // Deleted on another thread, so it commits rather than joining A's transaction.
                assertTrue(helper.submit<Boolean> { deleter.delete(stored.id) }.get(60, TimeUnit.SECONDS))
            }
        }
        val returnedA = try {
            bResult = bThread.submit<String> {
                writerB.save(prop(grounding = listOf("gB"), provenance = listOf(eB))).id
            }
            writerA.save(prop(grounding = listOf("gA"), provenance = listOf(eA)))
        } finally {
            releaseB.countDown()
            bThread.shutdown()
            helper.shutdownNow()
        }

        assertEquals(stored.id, bResult!!.get(60, TimeUnit.SECONDS))
        assertEquals(stored.id, returnedA.id)
        assertTrue(aEmbeds.get() >= 1, "A must have made W again")
        val winner = repository.findById(stored.id)!!
        assertEquals(listOf("g1", "gB", "gA"), winner.grounding, "neither writer's grounding is overwritten")
        assertEquals(setOf(e1, eB, eA), winner.provenanceEntries.toSet())
        assertEquals(1L, edgeCount(stored.id, "HAS_MENTION"))
        assertEquals(1, nodesWithText())
    }

    /**
     * Writer A finds S and loads it to merge g2. While A embeds, between that load and its checked
     * save, another writer rewrites S's text and commits. A's save is refused as stale, and the retry's
     * load sees the new text, so g2 goes onto a fresh node with the old text rather than onto the
     * rewritten claim.
     */
    @Test
    fun `E15 a rewrite committed while A embeds forces a stale retry that attaches nothing to it`() {
        val alice = "Alice works at Acme"
        val bob = "Bob left Acme"
        val stored = repository.save(prop(grounding = listOf("g1"), provenance = listOf(e1), text = alice))
        val stampBefore = stampOf(stored.id)
        val other = DrivinePropositionRepository(graphObjectManager, persistenceManager, embeddingService, transactionManager)
        val executor = Executors.newSingleThreadExecutor()
        val loads = AtomicInteger()
        val rewrites = AtomicInteger()
        val rewriteWhileEmbedding = object : EmbeddingService by embeddingService {
            override fun embed(text: String): FloatArray {
                if (loads.get() == 1 && rewrites.getAndIncrement() == 0) {
                    // Commits on another thread, because on A's thread the save would join A's transaction.
                    executor.submit { other.save(other.findById(stored.id)!!.copy(text = bob)) }.get(60, TimeUnit.SECONDS)
                }
                return embeddingService.embed(text)
            }
        }
        val writerA = DrivinePropositionRepository(graphObjectManager, persistenceManager, rewriteWhileEmbedding, transactionManager)
        writerA.beforeCheckedLoad = { loads.incrementAndGet() }

        val returned = try {
            writerA.save(prop(grounding = listOf("g2"), provenance = listOf(e1), text = alice))
        } finally {
            executor.shutdownNow()
        }

        assertEquals(1, rewrites.get(), "the rewrite committed once, during A's embed")
        assertTrue(loads.get() >= 2, "the refused save is retried with a new load; loads=${loads.get()}")
        val rewritten = repository.findById(stored.id)!!
        assertEquals(bob, rewritten.text)
        assertEquals(listOf("g1"), rewritten.grounding, "the rewritten claim must not get g2")
        assertTrue(stampBefore != stampOf(stored.id))
        assertEquals(1, nodesWithText(alice), "the old text is held by a new node")
        val fresh = repository.findById(idOfNodeWithText(alice))!!
        assertEquals(fresh.id, returned.id)
        assertTrue(fresh.id != stored.id)
        assertEquals(listOf("g2"), fresh.grounding)
    }

    /**
     * W carries an empty stamp, which no Drivine write gives a node. Writer A loads W to merge g2, and
     * while A embeds, another writer adds g9 and commits. A's save is still refused and tried again,
     * so g9 survives: the empty stamp is checked like any other.
     */
    @Test
    fun `E16 a winner with an empty stamp is still merged with a checked save`() {
        val stored = repository.save(prop(grounding = listOf("g1"), provenance = listOf(e1)))
        persistenceManager.execute(
            QuerySpecification.withStatement("MATCH (p:Proposition {id: \$id}) SET p.`__drivine.stamp` = ''")
                .bind(mapOf("id" to stored.id)),
        )
        assertEquals("", stampOf(stored.id))
        val other = DrivinePropositionRepository(graphObjectManager, persistenceManager, embeddingService, transactionManager)
        val executor = Executors.newSingleThreadExecutor()
        val loads = AtomicInteger()
        val writes = AtomicInteger()
        val writeWhileEmbedding = object : EmbeddingService by embeddingService {
            override fun embed(text: String): FloatArray {
                if (loads.get() >= 1 && writes.getAndIncrement() == 0) {
                    // Commits on another thread, because on A's thread the save would join A's transaction.
                    executor.submit {
                        val current = other.findById(stored.id)!!
                        other.save(current.copy(grounding = current.grounding + "g9"))
                    }.get(60, TimeUnit.SECONDS)
                }
                return embeddingService.embed(text)
            }
        }
        val writerA = DrivinePropositionRepository(graphObjectManager, persistenceManager, writeWhileEmbedding, transactionManager)
        writerA.beforeCheckedLoad = { loads.incrementAndGet() }

        val returned = try {
            writerA.save(prop(grounding = listOf("g2"), provenance = listOf(e2)))
        } finally {
            executor.shutdownNow()
        }

        assertEquals(1, writes.get(), "the other writer committed once, during A's embed")
        assertEquals(stored.id, returned.id)
        val reloaded = repository.findById(stored.id)!!
        assertEquals(listOf("g1", "g9", "g2"), reloaded.grounding, "the other writer's g9 is not overwritten")
        assertEquals(setOf(e1, e2), reloaded.provenanceEntries.toSet())
        assertEquals(1, nodesWithText())
    }

    /**
     * Writer A finds W and goes to merge g2 into it, but every time A loads W again it has been
     * deleted, and every time A goes to make it again another proposition under W's id is already
     * there. A gives up after its last attempt with a stale-object error instead of writing over that
     * proposition. The deletes and the competing writes are made on A's thread, so they join A's
     * transaction, and the error rolls all of it back.
     */
    @Test
    fun `E17 a recreate that loses every time fails as stale after the last attempt`() {
        val stored = repository.save(prop(grounding = listOf("g1"), provenance = listOf(e1)))
        val loads = AtomicInteger()
        val creates = AtomicInteger()
        val otherCopyFirst = object : EmbeddingService by embeddingService {
            override fun embed(text: String): FloatArray {
                // A embeds only to make W again, so each call comes just before one of A's creates.
                if (loads.get() > creates.get()) {
                    creates.incrementAndGet()
                    repository.save(stored.copy(grounding = listOf("g9"), provenanceEntries = emptyList()))
                }
                return embeddingService.embed(text)
            }
        }
        val writerA = DrivinePropositionRepository(graphObjectManager, persistenceManager, otherCopyFirst, transactionManager)
        writerA.beforeCheckedLoad = {
            loads.incrementAndGet()
            assertTrue(repository.delete(stored.id), "W is there to delete before each of A's loads")
        }

        assertThrows<StaleObjectException> {
            writerA.save(prop(grounding = listOf("g2"), provenance = listOf(e2)))
        }

        assertEquals(3, loads.get(), "one load per attempt")
        assertEquals(3, creates.get(), "every attempt went on to a create, and every create lost")
        assertEquals(emptyList<String>(), repository.findByGrounding("g2").map { it.id }, "nothing holds A's grounding")
        val after = repository.findById(stored.id)!!
        assertEquals(listOf("g1"), after.grounding, "the failed save is rolled back")
        assertEquals(setOf(e1), after.provenanceEntries.toSet())
        assertEquals(1, nodesWithText())
    }

    /**
     * Writer A inserts P with the text alice and finds W, which holds that text. Just before A loads
     * W again to merge, another writer rewrites W to bob, saves a proposition of its own under P's id
     * with the text carol and grounding g9, and commits. A sees W was rewritten and looks again.
     * Nothing holds alice now, but P's id is taken. A set out to insert P, so it must not write over
     * the other writer's proposition: it fails as stale, and P still reads carol with g9.
     */
    @Test
    fun `E18 an insert that looks again after its duplicate is rewritten leaves a proposition made under its id alone`() {
        val alice = "Alice works at Acme"
        val bob = "Bob left Acme"
        val carol = "Carol works at Acme"
        val winner = repository.save(prop(grounding = listOf("g1"), provenance = listOf(e1), text = alice))
        val incoming = prop(grounding = listOf("g2"), provenance = listOf(e2), text = alice)
        val other = DrivinePropositionRepository(graphObjectManager, persistenceManager, embeddingService, transactionManager)
        val executor = Executors.newSingleThreadExecutor()
        val writerA = DrivinePropositionRepository(graphObjectManager, persistenceManager, embeddingService, transactionManager)
        val loads = AtomicInteger()
        writerA.beforeCheckedLoad = {
            if (loads.incrementAndGet() == 1) {
                // Commits on another thread, because on A's thread the save would join A's transaction.
                executor.submit {
                    other.save(other.findById(winner.id)!!.copy(text = bob))
                    other.save(incoming.copy(text = carol, grounding = listOf("g9"), provenanceEntries = emptyList()))
                }.get(60, TimeUnit.SECONDS)
            }
        }

        val outcome = try {
            runCatching { writerA.save(incoming) }
        } finally {
            executor.shutdownNow()
        }

        assertEquals(1, loads.get(), "A reached its checked load once, and the second look found no duplicate")
        val claimed = repository.findById(incoming.id)!!
        assertEquals(carol, claimed.text, "A must not write over the proposition under P's id")
        assertEquals(listOf("g9"), claimed.grounding)
        assertEquals(emptyList<ProvenanceEntry>(), claimed.provenanceEntries)
        assertTrue(
            outcome.exceptionOrNull() is StaleObjectException,
            "a taken id is a conflict; got ${outcome.exceptionOrNull() ?: outcome.getOrNull()}",
        )
        val rewritten = repository.findById(winner.id)!!
        assertEquals(bob, rewritten.text)
        assertEquals(listOf("g1"), rewritten.grounding)
        assertEquals(0, nodesWithText(alice), "nothing of A's save was written")
        assertEquals(emptyList<String>(), repository.findByGrounding("g2").map { it.id })
    }

    /** Saves S (grounding g1, entry e1), then P with a new id (grounding g2, entry e2). */
    private fun collapseSecondOntoFirst(): Pair<Proposition, Proposition> {
        val stored = repository.save(prop(grounding = listOf("g1"), provenance = listOf(e1)))
        val incoming = prop(grounding = listOf("g2"), provenance = listOf(e2))
        val saved = repository.save(incoming)
        assertEquals(stored.id, saved.id, "the incoming proposition collapses onto the stored one")
        return stored to incoming
    }

    private fun prop(grounding: List<String>, provenance: List<ProvenanceEntry>, text: String = TEXT): Proposition =
        Proposition(
            contextId = ContextId(CONTEXT),
            text = text,
            mentions = listOf(EntityMention("span", "Person", "person-1", MentionRole.SUBJECT)),
            confidence = 0.8,
            grounding = grounding,
            provenanceEntries = provenance,
        )

    private fun evidence(uri: String): ProvenanceEntry =
        ProvenanceEntry(locator = UriLocator(uri), sourceRevision = "r1")

    private fun stampOf(id: String): String? {
        val loaded = graphObjectManager.load<PropositionView>(id)
        assertNotNull(loaded)
        return loaded!!.proposition.stamp
    }

    private fun nodesWithText(text: String = TEXT): Int =
        persistenceManager.getOne(
            QuerySpecification
                .withStatement(
                    "MATCH (p:Proposition {contextId: \$contextId}) WHERE p.text = \$text RETURN count(p) AS c",
                )
                .bind(mapOf("contextId" to CONTEXT, "text" to text))
                .transform(Long::class.java),
        ).toInt()

    private fun idOfNodeWithText(text: String = TEXT): String =
        persistenceManager.getOne(
            QuerySpecification
                .withStatement(
                    "MATCH (p:Proposition {contextId: \$contextId}) WHERE p.text = \$text RETURN p.id AS id",
                )
                .bind(mapOf("contextId" to CONTEXT, "text" to text))
                .transform(String::class.java),
        )

    private fun nodesWithId(id: String): Long =
        persistenceManager.getOne(
            QuerySpecification
                .withStatement("MATCH (p:Proposition {id: \$id}) RETURN count(p) AS c")
                .bind(mapOf("id" to id))
                .transform(Long::class.java),
        )

    private fun edgeCount(propositionId: String, type: String): Long =
        persistenceManager.getOne(
            QuerySpecification
                .withStatement("MATCH (:Proposition {id: \$id})-[r]->() WHERE type(r) = \$type RETURN count(r) AS c")
                .bind(mapOf("id" to propositionId, "type" to type))
                .transform(Long::class.java),
        )

    /** The exact-text path never asks the model, so any call to this fails the test. */
    private fun unusedAi(): Ai =
        Proxy.newProxyInstance(Ai::class.java.classLoader, arrayOf(Ai::class.java)) { proxy, method, args ->
            when (method.name) {
                "toString" -> "unused Ai"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                else -> throw UnsupportedOperationException("the model must not be called: ${method.name}")
            }
        } as Ai
}
