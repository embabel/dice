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
    fun `R1 statements differing only in a decimal point are not merged`() {
        val batch = listOf(
            fact(m1, sentence = "Alice owns 1.5 acres"),
            fact(m2, sentence = "Alice owns 15 acres"),
        )

        val results = reviser().reviseAll(batch, TestPropositionRepository(defaultScore = 0.3))

        assertEquals(2, results.size, "results: $results")
        val (first, second) = results.map(::revised)
        assertEquals("Alice owns 1.5 acres", first.text)
        assertEquals(listOf(m1), first.grounding)
        assertEquals("Alice owns 15 acres", second.text)
        assertEquals(listOf(m2), second.grounding)
    }

    @Test
    fun `R2 two different non-ASCII statements are not merged`() {
        val batch = listOf(
            fact(m1, sentence = "アリスはアクメで働いている"),
            fact(m2, sentence = "ボブはアクメで働いている"),
        )

        val results = reviser().reviseAll(batch, TestPropositionRepository(defaultScore = 0.3))

        assertEquals(2, results.size, "results: $results")
        val (first, second) = results.map(::revised)
        assertEquals(listOf(m1), first.grounding)
        assertEquals(listOf(m2), second.grounding)
    }

    @Test
    fun `R3 punctuation and case differences still merge`() {
        val batch = listOf(
            fact(m1, sentence = "Alice works at Acme."),
            fact(m2, sentence = "alice works at acme"),
        )

        val results = reviser().reviseAll(batch, TestPropositionRepository(defaultScore = 0.3))

        assertEquals(1, results.size, "results: $results")
        val kept = revised(results.single())
        assertEquals(listOf(m1, m2), kept.grounding)
        assertEquals(listOf(entry(m1), entry(m2)), kept.provenanceEntries)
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
    fun `R6 statements differing only in a combining mark are not merged`() {
        // The vowel sign in कुम is a combining mark, so without it both words read कम.
        val batch = listOf(
            fact(m1, sentence = "राम कम खाता है"),
            fact(m2, sentence = "राम कुम खाता है"),
        )

        val results = reviser().reviseAll(batch, TestPropositionRepository(defaultScore = 0.3))

        assertEquals(2, results.size, "results: $results")
        val (first, second) = results.map(::revised)
        assertEquals(listOf(m1), first.grounding)
        assertEquals(listOf(m2), second.grounding)
    }

    /** Revises the two sentences as one batch against an empty store. */
    private fun reviseTwo(one: String, other: String): List<RevisionResult> =
        reviser().reviseAll(
            listOf(fact(m1, sentence = one), fact(m2, sentence = other)),
            TestPropositionRepository(defaultScore = 0.3),
        )

    @Test
    fun `R7 a sign on a number keeps statements apart`() {
        val results = reviseTwo("The temperature is -5 degrees", "The temperature is 5 degrees")

        assertEquals(2, results.size, "results: $results")
        val (first, second) = results.map(::revised)
        assertEquals(listOf(m1), first.grounding)
        assertEquals(listOf(m2), second.grounding)
    }

    @Test
    fun `R8 a percent or currency sign keeps statements apart`() {
        for ((one, other) in listOf(
            "Growth was 5% this year" to "Growth was 5 this year",
            "It costs \$5" to "It costs 5",
        )) {
            val results = reviseTwo(one, other)

            assertEquals(2, results.size, "'$one' vs '$other' results: $results")
            val (first, second) = results.map(::revised)
            assertEquals(listOf(m1), first.grounding, "'$one'")
            assertEquals(listOf(m2), second.grounding, "'$other'")
        }
    }

    @Test
    fun `R9 sentence punctuation still merges`() {
        for ((one, other) in listOf(
            "Alice joined in version 2.0." to "alice joined in version 2.0",
            "Alice works at Acme!" to "Alice works at Acme",
        )) {
            val results = reviseTwo(one, other)

            assertEquals(1, results.size, "'$one' vs '$other' results: $results")
            assertEquals(listOf(m1, m2), revised(results.single()).grounding, "'$one' vs '$other'")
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
    fun `R5 a stored statement is not matched by a different number`() {
        val repository = TestPropositionRepository(defaultScore = 0.3)
        val stored = fact(m1, sentence = "Alice owns 1.5 acres")
        repository.save(stored)
        val incoming = fact(m2, sentence = "Alice owns 15 acres")

        val result = reviser().reviseAll(listOf(incoming), repository).single()

        assertTrue(result is RevisionResult.New, "result: $result")
        val kept = revised(result)
        assertEquals(incoming.id, kept.id)
        assertEquals(stored.reinforceCount, repository.findById(stored.id)!!.reinforceCount)
        assertFalse(kept.grounding.contains(m1), "grounding: ${kept.grounding}")
    }

    @Test
    fun `R11 grammatical punctuation next to a number still merges`() {
        for ((one, other) in listOf(
            "In 2024, Alice joined Acme" to "In 2024 Alice joined Acme",
            "Bob arrived at 3. Then he left" to "Bob arrived at 3 then he left",
        )) {
            val results = reviseTwo(one, other)

            assertEquals(1, results.size, "'$one' vs '$other' results: $results")
            assertEquals(listOf(m1, m2), revised(results.single()).grounding, "'$one' vs '$other'")
        }
    }

    @Test
    fun `R12 numeric punctuation keeps statements apart`() {
        for ((one, other) in listOf(
            "The low was -5 today" to "The low was 5 today",
            "Alice owns 1.5 acres" to "Alice owns 15 acres",
            "Acme has 1,000 staff" to "Acme has 1000 staff",
            "The train leaves at 10:30 today" to "The train leaves at 1030 today",
            "Growth was 5% this year" to "Growth was 5 this year",
            "The ticket costs \$5 now" to "The ticket costs 5 now",
            "The ticket costs 5€ now" to "The ticket costs 5 now",
        )) {
            val results = reviseTwo(one, other)

            assertEquals(2, results.size, "'$one' vs '$other' results: $results")
            val (first, second) = results.map(::revised)
            assertEquals(listOf(m1), first.grounding, "'$one'")
            assertEquals(listOf(m2), second.grounding, "'$other'")
        }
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
    fun `R14 punctuation inside a number keeps statements apart`() {
        for ((one, other) in listOf(
            "The score was 5-6 today" to "The score was 56 today",
            "Alice owns .5 acres" to "Alice owns 5 acres",
            "Alice ate 1/2 of the pie" to "Alice ate 12 of the pie",
            "Alice joined on 2024-10-5" to "Alice joined on 2024-1-05",
            "It was cold (-5 degrees)" to "It was cold (5 degrees)",
            "The reading was \"-5\"" to "The reading was \"5\"",
            "We set a=-5" to "We set a=5",
        )) {
            val results = reviseTwo(one, other)

            assertEquals(2, results.size, "'$one' vs '$other' results: $results")
            val (first, second) = results.map(::revised)
            assertEquals(listOf(m1), first.grounding, "'$one'")
            assertEquals(listOf(m2), second.grounding, "'$other'")
        }
    }

    @Test
    fun `R15 edge punctuation still merges`() {
        for ((one, other) in listOf(
            "(Alice works at Acme)" to "Alice works at Acme",
            "\"Alice works at Acme\"" to "Alice works at Acme",
            "アリスはアクメで働いている。" to "アリスはアクメで働いている",
            "¿Alice works at Acme?" to "alice works at acme",
        )) {
            val results = reviseTwo(one, other)

            assertEquals(1, results.size, "'$one' vs '$other' results: $results")
            assertEquals(listOf(m1, m2), revised(results.single()).grounding, "'$one' vs '$other'")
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

    @Test
    fun `R17 unit and factorial marks after a digit keep statements apart`() {
        for ((one, other) in listOf(
            "Bob is 6' tall" to "Bob is 6 tall",
            "Bob is 6'" to "Bob is 6",
            "The pipe is 5\" wide" to "The pipe is 5 wide",
            "The pipe is 5\"" to "The pipe is 5",
            "The answer is 5! today" to "The answer is 5 today",
            "The answer is 5!" to "The answer is 5",
        )) {
            val results = reviseTwo(one, other)

            assertEquals(2, results.size, "'$one' vs '$other' results: $results")
            val (first, second) = results.map(::revised)
            assertEquals(listOf(m1), first.grounding, "'$one'")
            assertEquals(listOf(m2), second.grounding, "'$other'")
        }
    }

    @Test
    fun `R18 a non-breaking space counts as a space`() {
        for ((one, other) in listOf(
            "Alice works at Acme" to "Alice works at Acme",
            "Alice  works at Acme" to "Alice works at Acme",
            "Alice works at Acme. " to "Alice works at Acme",
        )) {
            val results = reviseTwo(one, other)

            assertEquals(1, results.size, "'$one' vs '$other' results: $results")
            assertEquals(listOf(m1, m2), revised(results.single()).grounding, "'$one' vs '$other'")
        }
    }

    @Test
    fun `R19 clause punctuation from other scripts is dropped at a word edge`() {
        for ((one, other) in listOf(
            "قالت ليلى، نعم" to "قالت ليلى نعم",
            "هل هي هنا؟" to "هل هي هنا",
            "राम घर गया।" to "राम घर गया",
        )) {
            val results = reviseTwo(one, other)

            assertEquals(1, results.size, "'$one' vs '$other' results: $results")
            assertEquals(listOf(m1, m2), revised(results.single()).grounding, "'$one' vs '$other'")
        }
    }

    @Test
    fun `R20 a unit mark before a non-breaking space still keeps statements apart`() {
        val one = "Bob  is 6' tall"
        val other = "Bob is 6 tall"
        val results = reviseTwo(one, other)

        assertEquals(2, results.size, "'$one' vs '$other' results: $results")
        val (first, second) = results.map(::revised)
        assertEquals(listOf(m1), first.grounding, "'$one'")
        assertEquals(listOf(m2), second.grounding, "'$other'")
    }
}
