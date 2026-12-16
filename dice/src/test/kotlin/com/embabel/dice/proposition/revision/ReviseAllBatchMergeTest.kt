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
package com.embabel.dice.proposition.revision

import com.embabel.agent.core.ContextId
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.PropositionStatus
import com.embabel.dice.provenance.ContentAddressedLocator
import com.embabel.dice.provenance.ProvenanceEntry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant

/**
 * When one batch holds the same fact twice in one context, once for each of two items,
 * `reviseAll` merges the copies so the surviving proposition carries the evidence of both,
 * whatever order the copies come in.
 */
class ReviseAllBatchMergeTest {

    private val contextA = ContextId("a")
    private val contextB = ContextId("b")
    private val text = "Alice works at Acme"
    private val m1 = "11111111-1111-4111-8111-111111111111"
    private val m2 = "22222222-2222-4222-8222-222222222222"
    private val locator = ContentAddressedLocator("source-L")

    private fun entry(chunkId: String) =
        ProvenanceEntry(locator = locator, chunkId = chunkId, contentHash = "hash-of-$chunkId")

    /** The fact as stated for one item, with its own proposition id. */
    private fun fact(item: String, context: ContextId = contextA, sentence: String = text) =
        Proposition(
            contextId = context,
            text = sentence,
            mentions = emptyList(),
            confidence = 0.8,
            grounding = listOf(item),
        ).withProvenanceEntries(listOf(entry(item)))

    private fun reviser() = LlmPropositionReviser(llmOptions = io.mockk.mockk(), ai = io.mockk.mockk())

    private fun revised(result: RevisionResult): Proposition = when (result) {
        is RevisionResult.New -> result.proposition
        is RevisionResult.Merged -> result.revised
        is RevisionResult.Reinforced -> result.revised
        else -> error("unexpected result: $result")
    }

    @Test
    fun `E1 two copies for m1 and m2 against an empty store give one result holding both`() {
        val first = fact(m1)
        val second = fact(m2)
        assertNotEquals(first.id, second.id)

        val results = reviser().reviseAll(listOf(first, second), TestPropositionRepository(defaultScore = 0.97))

        assertEquals(1, results.size, "results: $results")
        val kept = revised(results.single())
        assertEquals(listOf(m1, m2), kept.grounding)
        assertEquals(listOf(entry(m1), entry(m2)), kept.provenanceEntries)
        assertEquals(first.reinforceCount, kept.reinforceCount)
    }

    @Test
    fun `E2 the copies in the other order give one result holding both in that order`() {
        val results = reviser().reviseAll(
            listOf(fact(m2), fact(m1)),
            TestPropositionRepository(defaultScore = 0.97),
        )

        assertEquals(1, results.size, "results: $results")
        val kept = revised(results.single())
        assertEquals(listOf(m2, m1), kept.grounding)
        assertEquals(listOf(entry(m2), entry(m1)), kept.provenanceEntries)
    }

    @Test
    fun `E3 a stored fact on m1 is reinforced once by either order and a lone m1 is a replay`() {
        for (batch in listOf(listOf(m1, m2), listOf(m2, m1))) {
            val repository = TestPropositionRepository(defaultScore = 0.97)
            val stored = fact(m1)
            repository.save(stored)

            val results = reviser().reviseAll(batch.map { fact(it) }, repository)

            assertEquals(1, results.size, "batch $batch results: $results")
            val result = results.single()
            assertFalse(result.isReplay, "batch $batch result: $result")
            val kept = revised(result)
            assertEquals(stored.id, kept.id, "batch $batch")
            assertEquals(stored.reinforceCount + 1, kept.reinforceCount, "batch $batch")
            assertTrue(kept.grounding.containsAll(listOf(m1, m2)), "batch $batch grounding: ${kept.grounding}")
            assertTrue(
                kept.provenanceEntries.containsAll(listOf(entry(m1), entry(m2))),
                "batch $batch entries: ${kept.provenanceEntries}",
            )
        }

        val repository = TestPropositionRepository(defaultScore = 0.97)
        val stored = fact(m1)
        repository.save(stored)
        val replay = reviser().reviseAll(listOf(fact(m1)), repository).single()
        assertTrue(replay.isReplay, "result: $replay")
        assertEquals(stored.reinforceCount, revised(replay).reinforceCount)
    }

    @Test
    fun `E4 the same sentence in two contexts gives two results each with its own evidence`() {
        val inA = fact(m1, context = contextA)
        val inB = fact(m2, context = contextB)

        val results = reviser().reviseAll(listOf(inA, inB), TestPropositionRepository(defaultScore = 0.97))

        assertEquals(2, results.size, "results: $results")
        val (keptA, keptB) = results.map(::revised)
        assertEquals(contextA, keptA.contextId)
        assertEquals(listOf(m1), keptA.grounding)
        assertEquals(listOf(entry(m1)), keptA.provenanceEntries)
        assertEquals(contextB, keptB.contextId)
        assertEquals(listOf(m2), keptB.grounding)
        assertEquals(listOf(entry(m2)), keptB.provenanceEntries)
    }

    @Test
    fun `E5 a batch without duplicates revises each proposition as it came in`() {
        val stored = fact(m1, sentence = "Bob lives in Paris")
        val batch = listOf(
            fact(m1, sentence = "Alice works at Acme"),
            fact(m2, sentence = "Bob lives in Paris"),
            fact(m2, sentence = "Carol owns a boat"),
        )

        fun run(): List<RevisionResult> {
            val repository = TestPropositionRepository(defaultScore = 0.3)
            repository.save(stored)
            return reviser().reviseAll(batch, repository)
        }

        val results = run()
        val again = run()

        assertEquals(3, results.size, "results: $results")
        assertEquals(results.map { it::class }, again.map { it::class })
        assertTrue(results[0] is RevisionResult.New, "result: ${results[0]}")
        assertTrue(results[1] is RevisionResult.Merged, "result: ${results[1]}")
        assertTrue(results[2] is RevisionResult.New, "result: ${results[2]}")
        for ((index, pair) in results.zip(again).withIndex()) {
            val (one, other) = pair.first to pair.second
            val kept = revised(one)
            val keptAgain = revised(other)
            assertEquals(keptAgain.id, kept.id, "result $index")
            assertEquals(keptAgain.contextId, kept.contextId, "result $index")
            assertEquals(keptAgain.text, kept.text, "result $index")
            assertEquals(keptAgain.grounding, kept.grounding, "result $index")
            assertEquals(keptAgain.provenanceEntries, kept.provenanceEntries, "result $index")
            assertEquals(keptAgain.sourceIds, kept.sourceIds, "result $index")
            assertEquals(keptAgain.reinforceCount, kept.reinforceCount, "result $index")
            assertEquals(keptAgain.confidence, kept.confidence, "result $index")
        }
        for (index in listOf(0, 2)) {
            val kept = revised(results[index])
            assertEquals(batch[index].id, kept.id)
            assertEquals(batch[index].grounding, kept.grounding)
            assertEquals(batch[index].provenanceEntries, kept.provenanceEntries)
            assertEquals(batch[index].reinforceCount, kept.reinforceCount)
        }
        assertEquals(stored.id, revised(results[1]).id)
    }

    @Test
    fun `E6 three copies with a repeated item give one result without a repeat`() {
        val copies = listOf(fact(m1), fact(m2), fact(m1))
        assertEquals(3, copies.map { it.id }.distinct().size)

        val results = reviser().reviseAll(copies, TestPropositionRepository(defaultScore = 0.97))

        assertEquals(1, results.size, "results: $results")
        val kept = revised(results.single())
        assertEquals(listOf(m1, m2), kept.grounding)
        assertEquals(listOf(entry(m1), entry(m2)), kept.provenanceEntries)
        assertEquals(copies.first().reinforceCount, kept.reinforceCount)
    }

    @Test
    fun `R4 the merged copy takes the lowest confidence in either order`() {
        val high = fact(m1).copy(confidence = 0.9)
        val low = fact(m2).copy(confidence = 0.2)

        for (batch in listOf(listOf(high, low), listOf(low, high))) {
            val results = reviser().reviseAll(batch, TestPropositionRepository(defaultScore = 0.3))

            assertEquals(1, results.size, "batch ${batch.map { it.confidence }} results: $results")
            val kept = revised(results.single())
            assertEquals(0.2, kept.confidence, "batch ${batch.map { it.confidence }}")
        }
    }

    @Test
    fun `R10 a merged confidence drop moves the decay anchor`() {
        val old = Instant.parse("2020-01-01T00:00:00Z")

        val dropped = reviser().reviseAll(
            listOf(fact(m1).copy(confidence = 0.9, contentRevised = old), fact(m2).copy(confidence = 0.2)),
            TestPropositionRepository(defaultScore = 0.3),
        )
        assertEquals(1, dropped.size, "results: $dropped")
        val lowered = revised(dropped.single())
        assertEquals(0.2, lowered.confidence)
        assertTrue(lowered.contentRevised.isAfter(old), "contentRevised: ${lowered.contentRevised}")

        val unchanged = reviser().reviseAll(
            listOf(fact(m1).copy(confidence = 0.2, contentRevised = old), fact(m2).copy(confidence = 0.9)),
            TestPropositionRepository(defaultScore = 0.3),
        )
        assertEquals(1, unchanged.size, "results: $unchanged")
        val kept = revised(unchanged.single())
        assertEquals(0.2, kept.confidence)
        assertEquals(old, kept.contentRevised)
    }

    @Test
    fun `R13 a stored copy first in the batch does not swallow new evidence`() {
        for (storedFirst in listOf(true, false)) {
            val repository = TestPropositionRepository(defaultScore = 0.3)
            val stored = fact(m1)
            repository.save(stored)
            val incoming = fact(m2)
            assertNotEquals(stored.id, incoming.id)
            val batch = if (storedFirst) listOf(stored, incoming) else listOf(incoming, stored)

            val results = reviser().reviseAll(batch, repository)

            assertEquals(1, results.size, "stored first $storedFirst results: $results")
            val kept = revised(results.single())
            assertEquals(stored.id, kept.id, "stored first $storedFirst")
            assertEquals(stored.reinforceCount + 1, kept.reinforceCount, "stored first $storedFirst")
            assertTrue(kept.grounding.containsAll(listOf(m1, m2)), "stored first $storedFirst grounding: ${kept.grounding}")
            assertTrue(
                kept.provenanceEntries.containsAll(listOf(entry(m1), entry(m2))),
                "stored first $storedFirst entries: ${kept.provenanceEntries}",
            )
        }
    }

    @Test
    fun `R16 a non-ACTIVE stored copy first keeps its own id`() {
        val repository = TestPropositionRepository(defaultScore = 0.3)
        val stored = fact(m1).withStatus(PropositionStatus.CONTRADICTED)
        repository.save(stored)
        val incoming = fact(m2)
        assertNotEquals(stored.id, incoming.id)

        val results = reviser().reviseAll(listOf(stored, incoming), repository)

        assertEquals(1, results.size, "results: $results")
        assertEquals(stored.id, revised(results.single()).id)
    }

    /** Revises the two sentences as one batch against an empty store. */
    private fun reviseTwo(one: String, other: String): List<RevisionResult> =
        reviser().reviseAll(
            listOf(fact(m1, sentence = one), fact(m2, sentence = other)),
            TestPropositionRepository(defaultScore = 0.3),
        )

    @Test
    fun `S1 the batch key merges copies that differ only in case, spacing or a trailing full stop`() {
        for ((one, other) in listOf(
            "Alice works at Acme." to "alice works at acme",
            "Alice  works at Acme." to "Alice works at Acme",
            "アリスはアクメで働いている。" to "アリスはアクメで働いている",
        )) {
            val results = reviseTwo(one, other)

            assertEquals(1, results.size, "'$one' vs '$other' results: $results")
            assertEquals(listOf(m1, m2), revised(results.single()).grounding, "'$one' vs '$other'")
        }
    }

    @Test
    fun `S2 copies main's key joins but the batch key does not are dropped as main drops them`() {
        for ((one, other) in listOf(
            "Alice owns 1.5 acres" to "Alice owns 15 acres",
            "The temperature is -5 degrees" to "The temperature is 5 degrees",
            "アリスはアクメで働いている" to "ボブはアクメで働いている",
            "In 2024, Alice joined Acme" to "In 2024 Alice joined Acme",
            "Bob is 6' tall" to "Bob is 6 tall",
            "Alice's car" to "Alices car",
            "The answer is 5!" to "The answer is 5",
            "Is Alice at Acme?" to "Is Alice at Acme",
            "アリスはアクメで働いている？" to "アリスはアクメで働いている",
            "アリスはアクメで働いている！" to "アリスはアクメで働いている",
            "The value is 0.333..." to "The value is 0.333",
            "The value is 0.333。。" to "The value is 0.333",
        )) {
            val results = reviseTwo(one, other)

            assertEquals(1, results.size, "'$one' vs '$other' results: $results")
            assertEquals(listOf(m1), revised(results.single()).grounding, "'$one' vs '$other'")
        }
    }

    @Test
    fun `S2b copies main's key keeps apart are both revised and never pooled`() {
        for ((one, other) in listOf(
            "Alice works at Acme" to "Alice\u00A0works at Acme",
            "Alice\u0085works at Acme" to "Alice works at Acme",
        )) {
            val results = reviseTwo(one, other)

            assertEquals(2, results.size, "'$one' vs '$other' results: $results")
            assertEquals(listOf(listOf(m1), listOf(m2)), results.map { revised(it).grounding })
        }
    }

    @Test
    fun `S3 a copy the batch key splits is dropped as main drops it and the stored fact is reinforced once`() {
        // The "15 acres" copy has the same main key as "1.5 acres", so it is dropped as main drops it.
        val m3 = "33333333-3333-4333-8333-333333333333"
        val repository = TestPropositionRepository(defaultScore = 0.3)
        val stored = fact(m1, sentence = "Alice owns 1.5 acres")
        repository.save(stored)

        val results = reviser().reviseAll(
            listOf(fact(m2, sentence = "Alice owns 1.5 acres"), fact(m3, sentence = "Alice owns 15 acres")),
            repository,
        )

        assertEquals(1, results.size, "results: $results")
        val kept = revised(results.single())
        assertEquals(stored.id, kept.id)
        assertTrue(kept.grounding.containsAll(listOf(m1, m2)), "grounding: ${kept.grounding}")
        assertFalse(m3 in kept.grounding, "grounding: ${kept.grounding}")
        assertEquals(1, kept.reinforceCount)
    }

    @Test
    fun `S4 two stored spellings that main keeps apart stay replays together`() {
        val spaced = "Alice\u00A0works at Acme"
        for (order in listOf(listOf(m1, m2), listOf(m2, m1))) {
            val repository = TestPropositionRepository(defaultScore = 0.3)
            repository.save(fact(m1))
            repository.save(fact(m2, sentence = spaced))
            val copies = order.map { fact(it, sentence = if (it == m1) text else spaced) }

            val results = reviser().reviseAll(copies, repository)

            assertEquals(2, results.size, "order $order results: $results")
            for (result in results) {
                val kept = revised(result)
                assertEquals(0, kept.reinforceCount, "order $order result: $result")
                assertEquals(0.8, kept.confidence, "order $order result: $result")
                assertEquals(1, kept.grounding.size, "order $order grounding: ${kept.grounding}")
            }
        }
    }

    @Test
    fun `S5 copies at different levels are not merged and no copy lists itself as a source`() {
        val raw = fact(m1)
        val abstraction = fact(m2).copy(level = 1, sourceIds = listOf(raw.id))

        val results = reviser().reviseAll(listOf(raw, abstraction), TestPropositionRepository(defaultScore = 0.3))
        assertEquals(1, results.size, "results: $results")
        assertEquals(listOf(m1), revised(results.single()).grounding)
        for (result in results) {
            val kept = revised(result)
            assertFalse(kept.id in kept.sourceIds, "result: $result")
        }

        val repository = TestPropositionRepository(defaultScore = 0.3)
        repository.save(abstraction)
        val again = reviser().reviseAll(listOf(abstraction, raw), repository)
        assertEquals(1, again.size, "results: $again")
        assertEquals(abstraction.id, revised(again.single()).id)
        for (result in again) {
            val kept = revised(result)
            assertFalse(kept.id in kept.sourceIds, "result: $result")
        }
    }

    @Test
    fun `S7 a same-text abstraction in a replay batch is dropped and adds nothing`() {
        // Lineage cycle: stored A, an abstraction X citing A, and a level-2 C citing X with A's text.
        val repository = TestPropositionRepository(defaultScore = 0.3)
        val a = fact(m1)
        val x = fact(m1, sentence = "Alice is employed").copy(level = 1, sourceIds = listOf(a.id))
        val c = fact(m2).copy(level = 2, sourceIds = listOf(x.id))
        repository.save(a)
        repository.save(x)

        val results = reviser().reviseAll(listOf(a, c), repository)

        assertEquals(1, results.size, "results: $results")
        val kept = revised(results.single())
        assertEquals(a.id, kept.id)
        assertEquals(a.reinforceCount, kept.reinforceCount)
        assertEquals(a.confidence, kept.confidence)
        assertEquals(a.sourceIds, kept.sourceIds)
        assertFalse(x.id in kept.sourceIds, "sourceIds: ${kept.sourceIds}")

        // Repeated count: a fresh raw replay on m1 plus an abstraction of that copy.
        val repo2 = TestPropositionRepository(defaultScore = 0.3)
        val stored = fact(m1)
        repo2.save(stored)
        val replay = fact(m1)
        val abstraction = fact(m1).copy(level = 1, sourceIds = listOf(replay.id))

        val again = reviser().reviseAll(listOf(replay, abstraction), repo2)

        assertEquals(1, again.size, "results: $again")
        val keptAgain = revised(again.single())
        assertEquals(stored.id, keptAgain.id)
        assertEquals(stored.reinforceCount, keptAgain.reinforceCount)
        assertEquals(stored.confidence, keptAgain.confidence)
        assertEquals(stored.sourceIds, keptAgain.sourceIds)
        assertFalse(keptAgain.id in keptAgain.sourceIds)
    }

    @Test
    fun `S8 a dropped copy's id is not left behind`() {
        val p = fact(m1)
        val a = fact(m2)
        val b = fact(m2).copy(level = 1, sourceIds = listOf(a.id))

        val results = reviser().reviseAll(listOf(p, a, b), TestPropositionRepository(defaultScore = 0.3))

        assertEquals(1, results.size, "results: $results")
        val kept = revised(results.single())
        assertEquals(listOf(m1, m2), kept.grounding)
        assertFalse(a.id in kept.sourceIds, "sourceIds: ${kept.sourceIds}")
        assertFalse(b.id in kept.sourceIds, "sourceIds: ${kept.sourceIds}")
        assertTrue(kept.sourceIds.isEmpty(), "sourceIds: ${kept.sourceIds}")
    }

    @Test
    fun `S9 pooling never adds source ids`() {
        // Repeated count: stored raw P and an abstraction B citing it, replayed with same-text
        // duplicates A and C, where C cites A. Main leaves every stored fact unchanged.
        val repository0 = TestPropositionRepository(defaultScore = 0.3)
        val p = fact(m1)
        val b = fact(m1).copy(level = 1, sourceIds = listOf(p.id))
        repository0.save(p)
        repository0.save(b)
        val a = fact(m1)
        val c = fact(m1).copy(sourceIds = listOf(a.id))

        val results0 = reviser().reviseAll(listOf(p, b, a, c), repository0)

        assertTrue(results0.isNotEmpty(), "results: $results0")
        for (result in results0) {
            val kept = revised(result)
            val original = listOf(p, b).single { it.id == kept.id }
            assertEquals(original.reinforceCount, kept.reinforceCount, "result: $result")
            assertEquals(original.confidence, kept.confidence, "result: $result")
            assertEquals(original.sourceIds, kept.sourceIds, "result: $result")
        }

        // Reversed, C leads and A pools into it. Main keeps C untouched as the lead, and C names a
        // source the stored P lacks, so main reinforces P once too. Pooling adds nothing to that.
        val repository1 = TestPropositionRepository(defaultScore = 0.3)
        repository1.save(p)
        repository1.save(b)
        val results1 = reviser().reviseAll(listOf(c, a, b, p), repository1)
        assertEquals(1, results1.size, "results: $results1")
        assertTrue(revised(results1.single()).id in setOf(p.id, b.id), "results: $results1")
        assertEquals(1, revised(results1.single()).reinforceCount, "results: $results1")

        // Lineage cycle: stored level-2 A, a level-1 X citing A, and a same-text level-2 copy citing X.
        val repository = TestPropositionRepository(defaultScore = 0.3)
        val base = "55555555-5555-4555-8555-555555555555"
        val top = fact(m1).copy(level = 2, sourceIds = listOf(base))
        val x = fact(m1, sentence = "Alice is employed").copy(level = 1, sourceIds = listOf(top.id))
        repository.save(top)
        repository.save(x)
        val copy = fact(m1).copy(level = 2, sourceIds = listOf(x.id))

        val cycle = reviser().reviseAll(listOf(top, copy), repository)

        assertEquals(1, cycle.size, "results: $cycle")
        val keptTop = revised(cycle.single())
        assertEquals(top.id, keptTop.id)
        assertEquals(top.reinforceCount, keptTop.reinforceCount)
        assertEquals(top.sourceIds, keptTop.sourceIds)
        assertFalse(x.id in keptTop.sourceIds, "sourceIds: ${keptTop.sourceIds}")

        // Self-link: K cites Z, and a same-text L cites K. K keeps exactly [Z].
        val z = "44444444-4444-4444-8444-444444444444"
        val k = fact(m1).copy(level = 1, sourceIds = listOf(z))
        val l = fact(m2).copy(level = 1, sourceIds = listOf(k.id))

        val link = reviser().reviseAll(listOf(k, l), TestPropositionRepository(defaultScore = 0.3))

        assertEquals(1, link.size, "results: $link")
        val keptK = revised(link.single())
        assertEquals(listOf(z), keptK.sourceIds)
        assertFalse(keptK.id in keptK.sourceIds)
        assertEquals(listOf(m1, m2), keptK.grounding)
    }
}
