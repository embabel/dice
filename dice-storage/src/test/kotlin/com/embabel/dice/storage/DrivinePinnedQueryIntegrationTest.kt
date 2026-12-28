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
import com.embabel.common.core.types.TextSimilaritySearchRequest
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.PropositionQuery
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest

/**
 * `PropositionQuery.pinned` must keep only pinned or only unpinned propositions. Drivine
 * `query` pushes filters through `applyFilters`, which has to apply that predicate.
 */
@SpringBootTest(classes = [TestApplication::class])
abstract class DrivinePinnedQueryIntegrationTest {

    @Autowired
    private lateinit var repository: DrivinePropositionRepository

    @AfterEach
    fun cleanUp() {
        repository.clearAll()
    }

    @Test
    fun `query with pinned true returns only the pinned proposition`() {
        val (pinned, unpinned) = seed()

        val hits = repository.query(contextQuery().withPinned(true))

        assertEquals(listOf(pinned.id), hits.map { it.id })
        assertTrue(hits.single().pinned)
        assertEquals(unpinned.id, repository.findById(unpinned.id)!!.id)
    }

    @Test
    fun `query with pinned false returns only the unpinned proposition`() {
        val (pinned, unpinned) = seed()

        val hits = repository.query(contextQuery().withPinned(false))

        assertEquals(listOf(unpinned.id), hits.map { it.id })
        assertFalse(hits.single().pinned)
        assertEquals(pinned.id, repository.findById(pinned.id)!!.id)
    }

    @Test
    fun `findPinned returns only the pinned proposition in the context`() {
        val (pinned, _) = seed()

        assertEquals(listOf(pinned.id), repository.findPinned(ContextId(CTX)).map { it.id })
    }

    @Test
    fun `count with pinned matches the filtered query`() {
        seed()

        assertEquals(1, repository.count(contextQuery().withPinned(true)))
        assertEquals(1, repository.count(contextQuery().withPinned(false)))
        assertEquals(2, repository.count(contextQuery()))
    }

    @Test
    fun `a live-decay query still honours pinned`() {
        val (pinned, _) = seed()
        val filter = contextQuery()
            .withPinned(true)
            .withMinEffectiveConfidence(0.0)
            .withDecayK(0.1)

        assertEquals(listOf(pinned.id), repository.query(filter).map { it.id })
    }

    @Test
    fun `filtered vector search honours pinned`() {
        val (pinned, _) = seed()
        val hits = repository.findSimilarWithScores(
            TextSimilaritySearchRequest(query = "pinned fact", topK = 10, similarityThreshold = 0.0),
            contextQuery().withPinned(true),
        )

        assertEquals(listOf(pinned.id), hits.map { it.match.id })
    }

    private fun seed(): Pair<Proposition, Proposition> {
        val pinned = repository.save(prop("pinned fact", pinned = true))
        val unpinned = repository.save(prop("unpinned fact", pinned = false))
        repository.save(prop("other context pinned", context = OTHER, pinned = true))

        assertTrue(repository.findById(pinned.id)!!.pinned, "save must persist the pin")
        assertFalse(repository.findById(unpinned.id)!!.pinned, "save must persist the unpinned flag")
        assertEquals(2, repository.query(contextQuery()).size)

        return pinned to unpinned
    }

    private fun contextQuery(): PropositionQuery = PropositionQuery.forContextId(ContextId(CTX))

    private fun prop(text: String, context: String = CTX, pinned: Boolean): Proposition =
        Proposition(
            contextId = ContextId(context),
            text = text,
            mentions = emptyList(),
            confidence = 0.9,
            pinned = pinned,
        )

    private companion object {
        const val CTX = "ctx"
        const val OTHER = "other"
    }
}
