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
package com.embabel.dice.common.resolver

import com.embabel.agent.api.common.Ai
import com.embabel.agent.api.common.PromptRunner
import com.embabel.agent.core.ContextId
import com.embabel.agent.core.DataDictionary
import com.embabel.agent.rag.model.Chunk
import com.embabel.agent.rag.model.NamedEntityData
import com.embabel.agent.rag.model.SimpleNamedEntityData
import com.embabel.common.ai.model.LlmOptions
import com.embabel.common.core.types.SimilarityResult
import com.embabel.dice.common.NewEntity
import com.embabel.dice.common.SourceAnalysisContext
import com.embabel.dice.common.SuggestedEntities
import com.embabel.dice.common.SuggestedEntity
import com.embabel.dice.entity.EntityExtractor
import com.embabel.dice.entity.EntityIncrementalAnalyzer
import com.embabel.dice.entity.EntityPipeline
import com.embabel.dice.incremental.BookmarkKey
import com.embabel.dice.incremental.InMemoryChunkHistoryStore
import com.embabel.dice.incremental.IncrementalSource
import com.embabel.dice.incremental.IncrementalSourceFormatter
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.net.SocketTimeoutException

/*
 * Contract for how LlmCandidateBakeoff treats a failed LLM call (embabel/dice#275).
 *
 * D1  With no retryable-failure test configured, a failed bakeoff call is "no match" (null).
 * D2  With no retryable-failure test configured, a failed single-candidate verification is "no match".
 * R1  A failure the test picks out is thrown from selectBestMatch unchanged, for the bakeoff call.
 * R2  The same holds for the single-candidate verification call.
 * R3  The test is asked about each cause, so a wrapped retryable failure still propagates.
 * N1  A failure the test does not pick out still resolves as "no match".
 * P1  Through EscalatingEntityResolver, a retryable failure propagates and no NewEntity is minted;
 *     without the test, the same failure mints a NewEntity as before.
 * P2  Through EntityIncrementalAnalyzer, a retryable failure fails the window and nothing is
 *     recorded, so the same window is analysed again on the next call.
 */
class LlmCandidateBakeoffTest {

    private val llmOptions = LlmOptions()

    private val brahms = SimpleNamedEntityData(
        id = "brahms-123",
        name = "Johannes Brahms",
        description = "German composer",
        labels = setOf("Composer"),
        properties = emptyMap(),
    )

    private val wagner = SimpleNamedEntityData(
        id = "wagner-456",
        name = "Richard Wagner",
        description = "German composer of operas",
        labels = setOf("Composer"),
        properties = emptyMap(),
    )

    private val suggested = SuggestedEntity(
        labels = listOf("Composer"),
        name = "Brahms",
        summary = "",
        chunkId = "chunk-1",
    )

    private val isTimeout: (Throwable) -> Boolean = { it is SocketTimeoutException }

    /** An Ai whose every LLM call throws [failure]. */
    private fun failingAi(failure: Exception): Ai {
        val ai = mockk<Ai>()
        val runner = mockk<PromptRunner>()
        every { ai.withLlm(any<LlmOptions>()) } returns runner
        every { runner.withId(any()) } returns runner
        every { runner.createObject(any<String>(), BakeoffSelection::class.java) } throws failure
        every { runner.createObject(any<String>(), VerificationResult::class.java) } throws failure
        return ai
    }

    private fun candidates(vararg entities: NamedEntityData) =
        entities.map { SimilarityResult(it, 0.8) }

    @Test
    fun `D1 by default a failed bakeoff call is no match`() {
        val bakeoff = LlmCandidateBakeoff.withLlm(llmOptions).withAi(failingAi(SocketTimeoutException("slow")))

        assertNull(bakeoff.selectBestMatch(suggested, candidates(brahms, wagner)))
    }

    @Test
    fun `D2 by default a failed verification call is no match`() {
        val bakeoff = LlmCandidateBakeoff.withLlm(llmOptions).withAi(failingAi(SocketTimeoutException("slow")))

        assertNull(bakeoff.selectBestMatch(suggested, candidates(brahms)))
    }

    @Test
    fun `R1 a retryable bakeoff failure propagates unchanged`() {
        val failure = SocketTimeoutException("slow")
        val bakeoff = LlmCandidateBakeoff.withLlm(llmOptions).withAi(failingAi(failure))
            .withRetryableFailure(isTimeout)

        val thrown = assertThrows(SocketTimeoutException::class.java) {
            bakeoff.selectBestMatch(suggested, candidates(brahms, wagner))
        }
        assertSame(failure, thrown)
    }

    @Test
    fun `R2 a retryable verification failure propagates unchanged`() {
        val failure = SocketTimeoutException("slow")
        val bakeoff = LlmCandidateBakeoff.withLlm(llmOptions).withAi(failingAi(failure))
            .withRetryableFailure(isTimeout)

        val thrown = assertThrows(SocketTimeoutException::class.java) {
            bakeoff.selectBestMatch(suggested, candidates(brahms))
        }
        assertSame(failure, thrown)
    }

    @Test
    fun `R3 a retryable failure wrapped by the LLM client still propagates as thrown`() {
        val failure = IllegalStateException("client gave up", SocketTimeoutException("slow"))
        val bakeoff = LlmCandidateBakeoff.withLlm(llmOptions).withAi(failingAi(failure))
            .withRetryableFailure(isTimeout)

        val thrown = assertThrows(IllegalStateException::class.java) {
            bakeoff.selectBestMatch(suggested, candidates(brahms, wagner))
        }
        assertSame(failure, thrown)
    }

    @Test
    fun `N1 a failure the test does not pick out is still no match`() {
        val bakeoff = LlmCandidateBakeoff.withLlm(llmOptions)
            .withAi(failingAi(IllegalArgumentException("unparseable reply")))
            .withRetryableFailure(isTimeout)

        assertNull(bakeoff.selectBestMatch(suggested, candidates(brahms, wagner)))
        assertNull(bakeoff.selectBestMatch(suggested, candidates(brahms)))
    }

    /** A searcher that finds Brahms and Wagner but is confident about neither, so the bakeoff runs. */
    private val unsureSearcher = object : CandidateSearcher {
        override fun search(suggested: SuggestedEntity, schema: DataDictionary) =
            SearchResult(confident = null, candidates = listOf(brahms, wagner))
    }

    private val schema = DataDictionary.fromClasses("bakeoff-failure")

    @Test
    fun `P1 through the resolver a retryable failure mints nothing, other failures still mint`() {
        val ai = failingAi(SocketTimeoutException("slow"))
        val input = SuggestedEntities(listOf(suggested))

        val retrying = EscalatingEntityResolver(
            searchers = listOf(unsureSearcher),
            candidateBakeoff = LlmCandidateBakeoff.withLlm(llmOptions).withAi(ai).withRetryableFailure(isTimeout),
        )
        assertThrows(SocketTimeoutException::class.java) { retrying.resolve(input, schema) }

        val defaults = EscalatingEntityResolver(
            searchers = listOf(unsureSearcher),
            candidateBakeoff = LlmCandidateBakeoff.withLlm(llmOptions).withAi(ai),
        )
        val resolutions = defaults.resolve(input, schema).resolutions
        assertEquals(1, resolutions.size)
        assertInstanceOf(NewEntity::class.java, resolutions.single())
    }

    private class ListSource(override val id: String, val items: List<String>) : IncrementalSource<String> {
        override val size: Int get() = items.size
        override fun getItems(start: Int, end: Int): List<String> = items.subList(start, end)
    }

    @Test
    fun `P2 a retryable failure fails the window and nothing is recorded`() {
        val extractor = object : EntityExtractor {
            override fun suggestEntities(chunk: Chunk, context: SourceAnalysisContext) =
                SuggestedEntities(listOf(suggested.copy(chunkId = chunk.id)), chunk.text)
        }
        val historyStore = InMemoryChunkHistoryStore()
        val analyzer = EntityIncrementalAnalyzer(
            pipeline = EntityPipeline.withExtractor(extractor),
            historyStore = historyStore,
            formatter = object : IncrementalSourceFormatter<String> {
                override fun format(items: List<String>): String = items.joinToString("\n")
            },
        )
        val contextId = ContextId("bakeoff-failure")
        val context = SourceAnalysisContext(
            schema = schema,
            entityResolver = EscalatingEntityResolver(
                searchers = listOf(unsureSearcher),
                candidateBakeoff = LlmCandidateBakeoff.withLlm(llmOptions)
                    .withAi(failingAi(SocketTimeoutException("slow")))
                    .withRetryableFailure(isTimeout),
            ),
            contextId = contextId,
        )
        val source = ListSource("conversation", listOf("I love Brahms", "a", "b", "c"))

        assertThrows(SocketTimeoutException::class.java) { analyzer.analyze(source, context) }
        assertNull(historyStore.getLastBookmark(BookmarkKey(contextId, source.id)))

        // Nothing was recorded, so the next call tries the same window again rather than skipping it.
        assertThrows(SocketTimeoutException::class.java) { analyzer.analyze(source, context) }
        assertNull(historyStore.getLastBookmark(BookmarkKey(contextId, source.id)))
    }
}
