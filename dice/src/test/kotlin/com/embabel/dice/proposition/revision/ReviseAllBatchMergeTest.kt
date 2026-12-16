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
import com.embabel.dice.provenance.ContentAddressedLocator
import com.embabel.dice.provenance.ProvenanceEntry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Pins what `reviseAll` does when one batch holds the same fact more than once: it keeps the
 * first copy and drops the later ones without a result, as main always has. Nothing from a
 * dropped copy is merged into the one that is kept.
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
    private fun fact(item: String, context: ContextId = contextA) =
        Proposition(
            contextId = context,
            text = text,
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
    fun `a later copy with the same text is dropped and the first copy is kept unchanged`() {
        val first = fact(m1).copy(confidence = 0.9)
        val later = fact(m2).copy(confidence = 0.2)

        val results = reviser().reviseAll(listOf(first, later), TestPropositionRepository(defaultScore = 0.97))

        assertEquals(1, results.size, "results: $results")
        val kept = revised(results.single())
        assertEquals(first.id, kept.id)
        assertEquals(first.grounding, kept.grounding)
        assertEquals(first.provenanceEntries, kept.provenanceEntries)
        assertEquals(first.confidence, kept.confidence)
        assertEquals(first.reinforceCount, kept.reinforceCount)
        assertEquals(first.sourceIds, kept.sourceIds)
    }

    @Test
    fun `the same sentence in two contexts in one batch keeps only the first copy, as main does`() {
        // Main's batch key is the text alone. The pipeline revises one chunk in one context per
        // call, so a mixed batch like this one does not come from it.
        val inA = fact(m1, context = contextA)
        val inB = fact(m2, context = contextB)

        val results = reviser().reviseAll(listOf(inA, inB), TestPropositionRepository(defaultScore = 0.97))

        assertEquals(1, results.size, "results: $results")
        val kept = revised(results.single())
        assertEquals(inA.id, kept.id)
        assertEquals(contextA, kept.contextId)
        assertEquals(listOf(m1), kept.grounding)
    }

    @Test
    fun `a stored fact replayed next to a fresh copy of the same item gets no extra count`() {
        val repository = TestPropositionRepository(defaultScore = 0.97)
        val stored = fact(m1)
        repository.save(stored)

        for (batch in listOf(listOf(stored, fact(m1)), listOf(fact(m1), fact(m1)))) {
            val results = reviser().reviseAll(batch, repository)

            assertEquals(1, results.size, "results: $results")
            val result = results.single()
            assertTrue(result.isReplay, "result: $result")
            val kept = revised(result)
            assertEquals(stored.id, kept.id)
            assertEquals(stored.reinforceCount, kept.reinforceCount)
            assertEquals(stored.confidence, kept.confidence)
            assertEquals(listOf(m1), kept.grounding)
        }
    }

    @Test
    fun `known limit - a later copy's extra grounding is not carried over`() {
        val fresh = reviser().reviseAll(listOf(fact(m1), fact(m2)), TestPropositionRepository(defaultScore = 0.97))

        assertEquals(1, fresh.size, "results: $fresh")
        val kept = revised(fresh.single())
        assertEquals(listOf(m1), kept.grounding)
        assertEquals(listOf(entry(m1)), kept.provenanceEntries)

        // Against a stored copy on m1, the m1 replay leads, so the batch is a replay and m2 is lost.
        val repository = TestPropositionRepository(defaultScore = 0.97)
        val stored = fact(m1)
        repository.save(stored)
        val replay = reviser().reviseAll(listOf(fact(m1), fact(m2)), repository).single()

        assertTrue(replay.isReplay, "result: $replay")
        assertFalse(m2 in revised(replay).grounding, "grounding: ${revised(replay).grounding}")
        assertEquals(stored.reinforceCount, revised(replay).reinforceCount)
    }
}
