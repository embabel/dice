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

import com.embabel.agent.core.ContextId
import com.embabel.dice.common.support.Sha256ContentHasher
import com.embabel.dice.incremental.WindowItems
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.provenance.ProvenanceEntry
import com.embabel.dice.provenance.ProvenanceEvidenceKey
import com.embabel.dice.provenance.SourceRevisionRef
import com.embabel.dice.provenance.UriLocator
import org.drivine.manager.PersistenceManager
import org.drivine.query.QuerySpecification
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource

/**
 * How the graph store's source-revision queries see the evidence of an incremental run that has a
 * revision set. Item evidence carries no revision, so only the revisionless query reaches it.
 * Window evidence carries the revision, so only the exact-revision query reaches it. A fact holding
 * both is reached by both. Expected ids are written out, never taken from the query under test.
 */
@SpringBootTest(classes = [TestApplication::class])
class DrivineItemEvidenceQueryIntegrationTest {

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun neo4jProperties(registry: DynamicPropertyRegistry) = Neo4jTestContainer.registerProperties(registry)
    }

    @Autowired
    private lateinit var repository: DrivinePropositionRepository

    @Autowired
    private lateinit var persistenceManager: PersistenceManager

    @AfterEach
    fun cleanUp() {
        repository.clearAll()
        persistenceManager.execute(QuerySpecification.withStatement("MATCH (s:Source) DETACH DELETE s"))
    }

    private val ctx = ContextId("item-evidence-query")
    private val otherCtx = ContextId("item-evidence-query-other")
    private val locator = UriLocator("https://example.com/conversation")
    private val ref = SourceRevisionRef(locator.key(), "r1")

    private fun itemEntry(index: Int) = ProvenanceEntry(
        locator = locator,
        chunkId = WindowItems.groundingId("ctx", "conv", "conv#$index"),
        contentHash = Sha256ContentHasher.hash("item $index text"),
    )

    private fun windowEntry() = ProvenanceEntry(
        locator = locator,
        chunkId = "window-chunk-1",
        contentHash = Sha256ContentHasher.hash("window text"),
        sourceRevision = "r1",
    )

    private fun fact(text: String, context: ContextId, entries: List<ProvenanceEntry>) =
        Proposition(
            contextId = context,
            text = text,
            mentions = emptyList(),
            confidence = 0.9,
            grounding = listOf("grounding-$text"),
            provenanceEntries = entries,
        )

    private class Seeded(val a: Proposition, val b: Proposition, val c: Proposition, val foreign: Proposition)

    private fun seed(): Seeded {
        val a = repository.save(fact("item only", ctx, listOf(itemEntry(1), itemEntry(2))))
        val b = repository.save(fact("window only", ctx, listOf(windowEntry())))
        val c = repository.save(fact("item and window", ctx, listOf(itemEntry(3), windowEntry())))
        val foreign = repository.save(fact("other context", otherCtx, listOf(itemEntry(4), windowEntry())))
        // The fixture is stored the way the tests assume before any query runs.
        assertEquals(setOf(itemEntry(1), itemEntry(2)), repository.findById(a.id)!!.provenanceEntries.toSet())
        assertEquals(setOf(windowEntry()), repository.findById(b.id)!!.provenanceEntries.toSet())
        assertEquals(setOf(itemEntry(3), windowEntry()), repository.findById(c.id)!!.provenanceEntries.toSet())
        assertNotNull(repository.findById(foreign.id))
        return Seeded(a, b, c, foreign)
    }

    private fun ids(list: List<Proposition>) = list.map { it.id }.toSet()

    @Test
    fun `L1 item-only fact is missed by the exact-revision query and found by the revisionless one`() {
        val s = seed()
        assertFalse(s.a.id in ids(repository.findBySourceRevision(ctx, ref)))
        assertTrue(s.a.id in ids(repository.findRevisionlessBySourceLocator(ctx, locator)))
    }

    @Test
    fun `L2 window-only fact is found by the exact-revision query and missed by the revisionless one`() {
        val s = seed()
        assertTrue(s.b.id in ids(repository.findBySourceRevision(ctx, ref)))
        assertFalse(s.b.id in ids(repository.findRevisionlessBySourceLocator(ctx, locator)))
    }

    @Test
    fun `L3 fact with both kinds of evidence is found by both queries`() {
        val s = seed()
        assertEquals(setOf(s.b.id, s.c.id), ids(repository.findBySourceRevision(ctx, ref)))
        assertEquals(setOf(s.a.id, s.c.id), ids(repository.findRevisionlessBySourceLocator(ctx, locator)))
    }

    @Test
    fun `L4 source key query returns the item-only, window-only and mixed facts`() {
        val s = seed()
        assertEquals(setOf(s.a.id, s.b.id, s.c.id), ids(repository.findBySourceKey(ctx, locator.key())))
    }

    @Test
    fun `L5 subtraction by evidence key takes one item entry and by bare locator key takes every item entry`() {
        val s = seed()
        val one = repository.subtractProvenance(s.a.id, listOf(ProvenanceEvidenceKey.encode(itemEntry(1))))!!
        assertEquals(listOf(itemEntry(2)), one.provenanceEntries)
        assertEquals(s.a.grounding, one.grounding)

        val none = repository.subtractProvenance(s.a.id, listOf(locator.key()))!!
        assertTrue(none.provenanceEntries.isEmpty(), "bare key removes the remaining item entry: ${none.provenanceEntries}")
        assertEquals(s.a.grounding, repository.findById(s.a.id)!!.grounding)
    }

    @Test
    fun `L5 bare locator key removes every item entry at once and keeps window evidence`() {
        val s = seed()
        val updated = repository.subtractProvenance(s.a.id, listOf(locator.key()))!!
        assertTrue(updated.provenanceEntries.isEmpty())
        assertEquals(s.a.grounding, updated.grounding)
        val mixed = repository.subtractProvenance(s.c.id, listOf(locator.key()))!!
        assertEquals(listOf(windowEntry()), mixed.provenanceEntries)
    }

    @Test
    fun `L6 a fact in another context is never returned`() {
        val s = seed()
        val all = ids(repository.findBySourceKey(ctx, locator.key())) +
            ids(repository.findBySourceRevision(ctx, ref)) +
            ids(repository.findRevisionlessBySourceLocator(ctx, locator))
        assertFalse(s.foreign.id in all)
    }
}
