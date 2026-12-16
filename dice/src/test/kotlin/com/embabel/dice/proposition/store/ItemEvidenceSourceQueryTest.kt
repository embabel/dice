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
package com.embabel.dice.proposition.store

import com.embabel.agent.core.ContextId
import com.embabel.dice.common.support.Sha256ContentHasher
import com.embabel.dice.incremental.WindowItems
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.PropositionRepository
import com.embabel.dice.proposition.ProvenanceSubtractionCapable
import com.embabel.dice.proposition.SourceRevisionQueryCapable
import com.embabel.dice.provenance.ProvenanceEntry
import com.embabel.dice.provenance.ProvenanceEvidenceKey
import com.embabel.dice.provenance.SourceRevisionRef
import com.embabel.dice.provenance.UriLocator
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * How source-revision queries see the evidence of an incremental run that has a revision set.
 * Item evidence carries no revision, so only the revisionless query reaches it. Window evidence
 * carries the revision, so only the exact-revision query reaches it. A fact holding both is
 * reached by both. The expected ids are written out, never taken from the query under test.
 */
abstract class ItemEvidenceSourceQueryContract {

    protected abstract fun newRepository(): PropositionRepository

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

    private class Seeded(
        val repository: PropositionRepository,
        val a: Proposition,
        val b: Proposition,
        val c: Proposition,
        val foreign: Proposition,
    ) {
        val queries: SourceRevisionQueryCapable get() = repository as SourceRevisionQueryCapable
    }

    private fun seed(): Seeded {
        val repository = newRepository()
        val a = fact("item only", ctx, listOf(itemEntry(1), itemEntry(2)))
        val b = fact("window only", ctx, listOf(windowEntry()))
        val c = fact("item and window", ctx, listOf(itemEntry(3), windowEntry()))
        val foreign = fact("other context", otherCtx, listOf(itemEntry(4), windowEntry()))
        repository.saveAll(listOf(a, b, c, foreign))
        // The fixture is stored the way the tests assume before any query runs.
        assertEquals(a.provenanceEntries.toSet(), repository.findById(a.id)!!.provenanceEntries.toSet())
        assertEquals(b.provenanceEntries.toSet(), repository.findById(b.id)!!.provenanceEntries.toSet())
        assertEquals(c.provenanceEntries.toSet(), repository.findById(c.id)!!.provenanceEntries.toSet())
        assertTrue(repository.findById(a.id)!!.provenanceEntries.all { it.sourceRevision == null })
        assertEquals(listOf("r1"), repository.findById(b.id)!!.provenanceEntries.map { it.sourceRevision })
        assertEquals(setOf(null, "r1"), repository.findById(c.id)!!.provenanceEntries.map { it.sourceRevision }.toSet())
        return Seeded(repository, a, b, c, foreign)
    }

    private fun ids(list: List<Proposition>) = list.map { it.id }.toSet()

    @Test
    fun `L1 item-only fact is missed by the exact-revision query and found by the revisionless one`() {
        val s = seed()
        val exact = ids(s.queries.findBySourceRevision(ctx, ref))
        assertFalse(s.a.id in exact, "exact revision must not return A: $exact")
        assertTrue(s.a.id in ids(s.queries.findRevisionlessBySourceLocator(ctx, locator)))
    }

    @Test
    fun `L2 window-only fact is found by the exact-revision query and missed by the revisionless one`() {
        val s = seed()
        assertTrue(s.b.id in ids(s.queries.findBySourceRevision(ctx, ref)))
        assertFalse(s.b.id in ids(s.queries.findRevisionlessBySourceLocator(ctx, locator)))
    }

    @Test
    fun `L3 fact with both kinds of evidence is found by both queries`() {
        val s = seed()
        assertTrue(s.c.id in ids(s.queries.findBySourceRevision(ctx, ref)))
        assertTrue(s.c.id in ids(s.queries.findRevisionlessBySourceLocator(ctx, locator)))
        assertEquals(
            setOf(s.b.id, s.c.id),
            ids(s.queries.findBySourceRevision(ctx, ref)),
        )
        assertEquals(
            setOf(s.a.id, s.c.id),
            ids(s.queries.findRevisionlessBySourceLocator(ctx, locator)),
        )
    }

    @Test
    fun `L4 source key query returns the item-only, window-only and mixed facts`() {
        val s = seed()
        assertEquals(setOf(s.a.id, s.b.id, s.c.id), ids(s.queries.findBySourceKey(ctx, locator.key())))
    }

    @Test
    fun `L6 a fact in another context is never returned`() {
        val s = seed()
        assertNotNull(s.repository.findById(s.foreign.id))
        val all = ids(s.queries.findBySourceKey(ctx, locator.key())) +
            ids(s.queries.findBySourceRevision(ctx, ref)) +
            ids(s.queries.findRevisionlessBySourceLocator(ctx, locator))
        assertFalse(s.foreign.id in all)
    }

    /** L5 for stores that subtract; the JSON store overrides it to assert the capability is absent. */
    @Test
    open fun `L5 subtraction by bare locator key takes every item entry and by evidence key only one`() {
        val s = seed()
        val store = s.repository as ProvenanceSubtractionCapable
        val one = store.subtractProvenance(s.a.id, listOf(ProvenanceEvidenceKey.encode(itemEntry(1))))!!
        assertEquals(listOf(itemEntry(2)), one.provenanceEntries)
        assertEquals(s.a.grounding, one.grounding)

        val none = store.subtractProvenance(s.a.id, listOf(locator.key()))!!
        assertTrue(none.provenanceEntries.isEmpty(), "bare key removes the remaining item entry: ${none.provenanceEntries}")
        assertEquals(s.a.grounding, none.grounding)
        assertEquals(s.a.grounding, s.repository.findById(s.a.id)!!.grounding)
    }

    @Test
    fun `L5 bare locator key removes every item entry at once and keeps window evidence`() {
        val s = seed()
        val store = s.repository as? ProvenanceSubtractionCapable ?: return
        val updated = store.subtractProvenance(s.a.id, listOf(locator.key()))!!
        assertTrue(updated.provenanceEntries.isEmpty())
        assertEquals(s.a.grounding, updated.grounding)
        val mixed = store.subtractProvenance(s.c.id, listOf(locator.key()))!!
        assertEquals(listOf(windowEntry()), mixed.provenanceEntries)
    }
}

class ItemEvidenceSourceQueryTest {

    @Nested
    inner class InMemory : ItemEvidenceSourceQueryContract() {
        override fun newRepository(): PropositionRepository = InMemoryPropositionRepository()
    }

    @Nested
    inner class JsonFile : ItemEvidenceSourceQueryContract() {

        @TempDir
        lateinit var tempDir: Path

        override fun newRepository(): PropositionRepository =
            JsonFilePropositionRepository(tempDir.resolve("propositions.json"))

        @Test
        override fun `L5 subtraction by bare locator key takes every item entry and by evidence key only one`() {
            assertFalse(newRepository() is ProvenanceSubtractionCapable)
        }
    }
}
