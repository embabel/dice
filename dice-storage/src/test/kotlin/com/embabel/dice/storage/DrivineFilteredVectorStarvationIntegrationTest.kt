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
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest

/**
 * A filtered vector search must keep eligible hits when closer propositions in another context
 * would fill K. The decoys share the query text, so they score 1.0. The eligible hit uses other
 * text, so a search that takes the global nearest K and then filters returns nothing.
 */
@SpringBootTest(classes = [TestApplication::class])
abstract class DrivineFilteredVectorStarvationIntegrationTest {

    @Autowired
    private lateinit var repository: DrivinePropositionRepository

    @AfterEach
    fun cleanUp() {
        repository.clearAll()
    }

    @Test
    fun `a context filter keeps the eligible hit when nearer propositions fill K`() {
        val eligible = seedStarvedSearch()
        val request = TextSimilaritySearchRequest(query = QUERY, topK = TOP_K, similarityThreshold = 0.0)

        val unfiltered = repository.findSimilarWithScores(request)
        assertEquals(TOP_K, unfiltered.size)
        assertTrue(unfiltered.all { it.match.contextId.value.startsWith("decoy-") }) {
            "the unfiltered nearest $TOP_K should be decoys, got ${unfiltered.map { it.match.contextId.value }}"
        }

        val hits = repository.findSimilarWithScores(request, PropositionQuery.forContextId(ContextId(WANTED)))
        assertEquals(listOf(eligible.id), hits.map { it.match.id })
    }

    @Test
    fun `a live-decay filter keeps the eligible hit when nearer propositions fill K`() {
        val eligible = seedStarvedSearch()
        val request = TextSimilaritySearchRequest(query = QUERY, topK = TOP_K, similarityThreshold = 0.0)
        val filter = PropositionQuery.forContextId(ContextId(WANTED))
            .withMinEffectiveConfidence(0.5)
            .withDecayK(0.1)

        val hits = repository.findSimilarWithScores(request, filter)
        assertEquals(listOf(eligible.id), hits.map { it.match.id })
    }

    private fun seedStarvedSearch(): Proposition {
        repeat(DECOYS) { i ->
            repository.save(
                Proposition(
                    contextId = ContextId("decoy-$i"),
                    text = QUERY,
                    mentions = emptyList(),
                    confidence = 0.9,
                ),
            )
        }
        return repository.save(
            Proposition(
                contextId = ContextId(WANTED),
                text = "an eligible fact in the requested context",
                mentions = emptyList(),
                confidence = 0.9,
            ),
        )
    }

    private companion object {
        const val QUERY = "starvation query"
        const val WANTED = "wanted"
        const val TOP_K = 3
        const val DECOYS = 5
    }
}
