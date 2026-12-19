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
package com.embabel.dice.common.resolver.searcher

import com.embabel.agent.core.DataDictionary
import com.embabel.agent.rag.service.NamedEntityDataRepository
import com.embabel.dice.common.NewEntity
import com.embabel.dice.common.SuggestedEntities
import com.embabel.dice.common.SuggestedEntity
import com.embabel.dice.common.resolver.EscalatingEntityResolver
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.SocketTimeoutException

/*
 * Contract for how VectorCandidateSearcher treats a failed vector search (embabel/dice#275).
 *
 * D1  With no retryable-failure test configured, a failed search finds no candidates.
 * R1  A failure the test picks out, directly or as a cause, is thrown from search unchanged.
 * N1  A failure the test does not pick out still finds no candidates.
 * P1  Through EscalatingEntityResolver, a retryable failure propagates and no NewEntity is minted;
 *     without the test, the same failure mints a NewEntity as before.
 */
class VectorCandidateSearcherRetryableFailureTest {

    private val schema = DataDictionary.fromClasses("vector-failure")

    private val suggested = SuggestedEntity(
        labels = listOf("Composer"),
        name = "Brahms",
        summary = "",
        chunkId = "chunk-1",
    )

    private val isTimeout: (Throwable) -> Boolean = { it is SocketTimeoutException }

    /** A repository whose vector search always throws [failure]. */
    private fun failingRepository(failure: Exception): NamedEntityDataRepository {
        val repository = mockk<NamedEntityDataRepository>(relaxed = true)
        every { repository.vectorSearch(any(), any(), any()) } throws failure
        return repository
    }

    @Test
    fun `D1 by default a failed search finds no candidates`() {
        val searcher = VectorCandidateSearcher(failingRepository(SocketTimeoutException("slow")))

        val result = searcher.search(suggested, schema)

        assertNull(result.confident)
        assertTrue(result.candidates.isEmpty())
    }

    @Test
    fun `R1 a retryable failure propagates unchanged, also when wrapped`() {
        val direct = SocketTimeoutException("slow")
        val wrapped = IllegalStateException("embedding failed", SocketTimeoutException("slow"))

        for (failure in listOf(direct, wrapped)) {
            val searcher = VectorCandidateSearcher(failingRepository(failure)).withRetryableFailure(isTimeout)
            val thrown = assertThrows(Exception::class.java) { searcher.search(suggested, schema) }
            assertSame(failure, thrown)
        }
    }

    @Test
    fun `N1 a failure the test does not pick out still finds no candidates`() {
        val searcher = VectorCandidateSearcher(failingRepository(IllegalArgumentException("bad filter")))
            .withRetryableFailure(isTimeout)

        val result = searcher.search(suggested, schema)

        assertNull(result.confident)
        assertTrue(result.candidates.isEmpty())
    }

    @Test
    fun `P1 through the resolver a retryable failure mints nothing, other failures still mint`() {
        val repository = failingRepository(SocketTimeoutException("slow"))
        val input = SuggestedEntities(listOf(suggested))

        val retrying = EscalatingEntityResolver(
            searchers = listOf(VectorCandidateSearcher(repository).withRetryableFailure(isTimeout)),
        )
        assertThrows(SocketTimeoutException::class.java) { retrying.resolve(input, schema) }

        val defaults = EscalatingEntityResolver(searchers = listOf(VectorCandidateSearcher(repository)))
        val resolutions = defaults.resolve(input, schema).resolutions
        assertEquals(1, resolutions.size)
        assertInstanceOf(NewEntity::class.java, resolutions.single())
    }
}
