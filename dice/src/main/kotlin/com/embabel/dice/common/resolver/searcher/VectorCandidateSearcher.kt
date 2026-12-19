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
import com.embabel.agent.rag.filter.EntityFilter
import com.embabel.agent.rag.model.NamedEntityData
import com.embabel.agent.rag.service.NamedEntityDataRepository
import com.embabel.common.core.types.TextSimilaritySearchRequest
import com.embabel.dice.common.SuggestedEntity
import com.embabel.dice.common.resolver.CandidateSearcher
import com.embabel.dice.common.resolver.ResolutionLevel
import com.embabel.dice.common.resolver.SearchResult
import com.embabel.dice.common.resolver.isRetryableFailure
import org.slf4j.LoggerFactory

/**
 * Searches using vector/embedding similarity.
 *
 * Returns a confident match if exactly 1 result exceeds the auto-accept threshold.
 * Otherwise returns all candidates above the minimum threshold for potential LLM arbitration.
 *
 * A failed vector search (for example a failed embedding call) counts as "no candidates" by default,
 * so the resolver may go on to mint a new entity. When a failure only means "try again later", give
 * [withRetryableFailure] a test for it: a matching failure is thrown out of [search] instead, so the
 * pipeline fails the chunk or window and nothing is minted or recorded for it.
 *
 * @param repository The repository for vector search
 * @param autoAcceptThreshold Similarity above this returns confident match (if exactly 1)
 * @param candidateThreshold Minimum similarity to be considered a candidate
 * @param topK Maximum candidates to retrieve
 * @param retryableFailure Picks out search failures to throw rather than treat as "no candidates";
 *   null (the default) treats every failure as "no candidates". See [withRetryableFailure].
 */
class VectorCandidateSearcher @JvmOverloads constructor(
    private val repository: NamedEntityDataRepository,
    private val autoAcceptThreshold: Double = 0.95,
    private val candidateThreshold: Double = 0.7,
    private val topK: Int = 10,
    private val retryableFailure: ((Throwable) -> Boolean)? = null,
) : CandidateSearcher {

    override val resolutionLevel = ResolutionLevel.EMBEDDING_MATCH

    private val logger = LoggerFactory.getLogger(VectorCandidateSearcher::class.java)

    override fun search(
        suggested: SuggestedEntity,
        schema: DataDictionary,
    ): SearchResult {
        val candidates = mutableListOf<NamedEntityData>()

        try {
            val query = "${suggested.name} ${suggested.summary}"
            val labelFilter = EntityFilter.hasAnyLabel(suggested.labels.toSet())
            val results = repository.vectorSearch(
                TextSimilaritySearchRequest(
                    query = query,
                    similarityThreshold = candidateThreshold,
                    topK = topK,
                ),
                entityFilter = labelFilter,
            )

            candidates.addAll(results.map { it.match })

            // Find results above auto-accept threshold
            val highConfidenceMatches = results.filter { it.score >= autoAcceptThreshold }

            // Confident only if exactly 1 high-confidence match
            if (highConfidenceMatches.size == 1) {
                val match = highConfidenceMatches.first()
                logger.debug(
                    "EMBEDDING: '{}' -> '{}' (score: {} >= {})",
                    suggested.name, match.match.name, match.score, autoAcceptThreshold
                )
                return SearchResult(confident = match.match, candidates = candidates)
            }
        } catch (e: Exception) {
            if (isRetryableFailure(retryableFailure, e)) {
                logger.warn("Vector search failed and will be retried later: {}", e.javaClass.name)
                throw e
            }
            logger.warn("Vector search failed, so it found no candidates: {}", e.javaClass.name)
            logger.debug("Vector search failed for '{}'", suggested.name, e)
        }

        return SearchResult.candidates(candidates)
    }

    /**
     * Say which search failures mean "try again later" rather than "no candidates".
     *
     * By default a failed vector search finds no candidates, so the resolver may mint a new entity
     * even though a match exists. A failure for which [isRetryable] returns true, for the exception
     * itself or any of its causes, is thrown out of [search] unchanged, so the pipeline fails the
     * chunk or window and it can be analysed again later. Other failures still find no candidates.
     *
     * The default chains in [DefaultCandidateSearchers] use a vector searcher without this test;
     * to opt in, build the chain yourself:
     * ```kotlin
     * val searchers = DefaultCandidateSearchers.withoutVector(repository) +
     *     VectorCandidateSearcher(repository).withRetryableFailure { it is java.net.SocketTimeoutException }
     * ```
     *
     * @param isRetryable Returns true for a failure that should propagate
     * @return New searcher with the same thresholds that throws the failures [isRetryable] picks out
     */
    fun withRetryableFailure(isRetryable: (Throwable) -> Boolean): VectorCandidateSearcher =
        VectorCandidateSearcher(repository, autoAcceptThreshold, candidateThreshold, topK, isRetryable)

    companion object {
        @JvmStatic
        fun create(repository: NamedEntityDataRepository): VectorCandidateSearcher =
            VectorCandidateSearcher(repository)
    }
}
