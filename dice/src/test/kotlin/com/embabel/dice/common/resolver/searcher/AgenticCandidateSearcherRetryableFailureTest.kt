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

import com.embabel.agent.api.common.Ai
import com.embabel.agent.api.common.PromptRunner
import com.embabel.agent.core.DataDictionary
import com.embabel.agent.rag.service.NamedEntityDataRepository
import com.embabel.common.ai.model.LlmOptions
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
 * Contract for how AgenticCandidateSearcher treats a failed LLM call (embabel/dice#275).
 *
 * D1  With no retryable-failure test configured, a failed call finds no candidates.
 * R1  A failure the test picks out, directly or as a cause, is thrown from search unchanged.
 * N1  A failure the test does not pick out still finds no candidates.
 * P1  Through EscalatingEntityResolver, a retryable failure propagates and no NewEntity is minted;
 *     without the test, the same failure mints a NewEntity as before.
 */
class AgenticCandidateSearcherRetryableFailureTest {

    private val schema = DataDictionary.fromClasses("agentic-failure")

    private val llmOptions = LlmOptions()

    private val repository = mockk<NamedEntityDataRepository>(relaxed = true)

    private val suggested = SuggestedEntity(
        labels = listOf("Composer"),
        name = "Brahms",
        summary = "",
        chunkId = "chunk-1",
    )

    private val isTimeout: (Throwable) -> Boolean = { it is SocketTimeoutException }

    /** An Ai whose agentic search call always throws [failure]. */
    private fun failingAi(failure: Exception): Ai {
        val ai = mockk<Ai>()
        val runner = mockk<PromptRunner>()
        every { ai.withLlm(any<LlmOptions>()) } returns runner
        every { runner.withId(any()) } returns runner
        every { runner.withReference(any()) } returns runner
        every { runner.createObject(any<String>(), AgenticSearchResult::class.java) } throws failure
        return ai
    }

    @Test
    fun `D1 by default a failed call finds no candidates`() {
        val searcher = AgenticCandidateSearcher(repository, failingAi(SocketTimeoutException("slow")), llmOptions)

        val result = searcher.search(suggested, schema)

        assertNull(result.confident)
        assertTrue(result.candidates.isEmpty())
    }

    @Test
    fun `R1 a retryable failure propagates unchanged, also when wrapped`() {
        val direct = SocketTimeoutException("slow")
        val wrapped = IllegalStateException("LLM call failed", SocketTimeoutException("slow"))

        for (failure in listOf(direct, wrapped)) {
            val searcher = AgenticCandidateSearcher(repository, failingAi(failure), llmOptions)
                .withRetryableFailure(isTimeout)
            val thrown = assertThrows(Exception::class.java) { searcher.search(suggested, schema) }
            assertSame(failure, thrown)
        }
    }

    @Test
    fun `N1 a failure the test does not pick out still finds no candidates`() {
        val searcher = AgenticCandidateSearcher(repository, failingAi(IllegalArgumentException("bad")), llmOptions)
            .withRetryableFailure(isTimeout)

        val result = searcher.search(suggested, schema)

        assertNull(result.confident)
        assertTrue(result.candidates.isEmpty())
    }

    @Test
    fun `P1 through the resolver a retryable failure mints nothing, other failures still mint`() {
        val ai = failingAi(SocketTimeoutException("slow"))
        val input = SuggestedEntities(listOf(suggested))

        val retrying = EscalatingEntityResolver(
            searchers = listOf(AgenticCandidateSearcher(repository, ai, llmOptions).withRetryableFailure(isTimeout)),
        )
        assertThrows(SocketTimeoutException::class.java) { retrying.resolve(input, schema) }

        val defaults = EscalatingEntityResolver(searchers = listOf(AgenticCandidateSearcher(repository, ai, llmOptions)))
        val resolutions = defaults.resolve(input, schema).resolutions
        assertEquals(1, resolutions.size)
        assertInstanceOf(NewEntity::class.java, resolutions.single())
    }
}
