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
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Pins how a fact grounded on item grounding ids replays through the reviser. Every incoming
 * fact is a new proposition with its own id, as the pipeline produces it.
 */
class ItemAttributionReplayContractTest {

    private val context = ContextId("c")
    private val text = "Alice works at Acme"
    private val g1 = "11111111-1111-4111-8111-111111111111"
    private val g2 = "22222222-2222-4222-8222-222222222222"
    private val hash1 = "hash-of-item-1"
    private val hash2 = "hash-of-item-2"
    private val locator = ContentAddressedLocator("source-L")

    private lateinit var repository: TestPropositionRepository
    private lateinit var stored: Proposition

    @BeforeEach
    fun storeAttributedFact() {
        repository = TestPropositionRepository(defaultScore = 0.97)
        stored = fact(listOf(g1), listOf(entry(locator, g1, hash1)))
        repository.save(stored)
    }

    private fun entry(locator: ContentAddressedLocator, chunkId: String, hash: String) =
        ProvenanceEntry(locator = locator, chunkId = chunkId, contentHash = hash)

    private fun fact(grounding: List<String>, entries: List<ProvenanceEntry>) =
        Proposition(
            contextId = context,
            text = text,
            mentions = emptyList(),
            confidence = 0.8,
            grounding = grounding,
        ).withProvenanceEntries(entries)

    private fun revise(incoming: Proposition): RevisionResult {
        assertFalse(incoming.id == stored.id, "the incoming fact must have its own id")
        return LlmPropositionReviser(llmOptions = io.mockk.mockk(), ai = io.mockk.mockk())
            .reviseAll(listOf(incoming), repository)
            .single()
    }

    private fun revised(result: RevisionResult): Proposition = when (result) {
        is RevisionResult.Merged -> result.revised
        is RevisionResult.Reinforced -> result.revised
        else -> error("expected a merge or reinforcement: $result")
    }

    @Test
    fun `the same item again is a replay`() {
        val result = revise(fact(listOf(g1), listOf(entry(locator, g1, hash1))))

        assertTrue(result.isReplay, "result: $result")
        val kept = revised(result)
        assertEquals(stored.id, kept.id)
        assertEquals(stored.reinforceCount, kept.reinforceCount)
        assertEquals(stored.confidence, kept.confidence)
    }

    @Test
    fun `a second item counts once`() {
        val result = revise(
            fact(
                listOf(g1, g2),
                listOf(entry(locator, g1, hash1), entry(locator, g2, hash2)),
            ),
        )

        assertFalse(result.isReplay)
        val kept = revised(result)
        assertEquals(stored.id, kept.id)
        assertEquals(stored.reinforceCount + 1, kept.reinforceCount)
        assertTrue(kept.grounding.containsAll(listOf(g1, g2)), "grounding: ${kept.grounding}")
    }

    @Test
    fun `a window chunk id next to the item counts again, which is why it is left off`() {
        val windowChunkId = "window-chunk-1"
        val result = revise(fact(listOf(g1, windowChunkId), listOf(entry(locator, g1, hash1))))

        assertFalse(result.isReplay)
        assertEquals(stored.reinforceCount + 1, revised(result).reinforceCount)
    }

    @Test
    fun `a different source locator for the same item counts again`() {
        val otherLocator = ContentAddressedLocator("source-M")
        val result = revise(fact(listOf(g1), listOf(entry(otherLocator, g1, hash1))))

        assertFalse(result.isReplay)
        assertEquals(stored.reinforceCount + 1, revised(result).reinforceCount)
    }
}
