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
package com.embabel.dice.proposition.store

import com.embabel.agent.core.ContextId
import com.embabel.agent.rag.service.Cluster
import com.embabel.agent.rag.service.RetrievableIdentifier
import com.embabel.common.ai.model.EmbeddingService
import com.embabel.common.core.types.SimilarityResult
import com.embabel.common.core.types.TextSimilaritySearchRequest
import com.embabel.common.core.types.ZeroToOne
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.ProvenanceScanningSourceRevisionQueries
import com.embabel.dice.proposition.ProvenanceSubtractionCapable
import com.embabel.dice.proposition.PropositionQuery
import com.embabel.dice.proposition.PropositionReembedReport
import com.embabel.dice.proposition.PropositionRepository
import com.embabel.dice.proposition.PropositionStatus
import com.embabel.dice.proposition.matchesFilters
import com.embabel.dice.proposition.reembed
import com.embabel.dice.proposition.startingAt
import com.embabel.dice.provenance.ProvenanceEntry
import com.embabel.dice.store.ScopedReads
import org.jetbrains.annotations.ApiStatus
import org.slf4j.LoggerFactory
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory implementation of PropositionRepository with optional vector similarity search.
 * Thread-safe using ConcurrentHashMap, but not intended for production use.
 *
 * The embedding service is optional. When one is supplied, embeddings are computed and cached
 * for cosine similarity search and clustering. When it is absent (the default), the vector
 * similarity and clustering paths degrade gracefully to empty results, while plain storage and
 * lookups (save, findById, findAll, findByContextIdValue, etc.) keep working. This lets consumers
 * that only need store-and-retrieve construct the repository without supplying an embedder.
 *
 * @param embeddingService optional embedder; when null, vector paths return empty results.
 * @param keepUnembedded when true, a save whose embed fails stores the proposition without a vector
 * instead of throwing; [embedMissing] embeds it later. False by default: the save then throws and
 * changes nothing.
 */
class InMemoryPropositionRepository @JvmOverloads constructor(
    private val embeddingService: EmbeddingService? = null,
    private val keepUnembedded: Boolean = false,
) : PropositionRepository, ProvenanceScanningSourceRevisionQueries, ProvenanceSubtractionCapable {

    private val logger = LoggerFactory.getLogger(InMemoryPropositionRepository::class.java)

    private val propositions = ConcurrentHashMap<String, Proposition>()
    private val embeddings = ConcurrentHashMap<String, FloatArray>()

    /** First id the last [reembedAll] did not attempt; the next call starts there. */
    @Volatile
    private var reembedResumeFromId: String? = null

    /**
     * Starts where the last call stopped; see [PropositionRepository.reembedAll]. Saves without
     * `keepUnembedded`, so a failed embed is reported rather than counted as re-embedded.
     */
    override fun reembedAll(): PropositionReembedReport {
        val attempt = reembed(findAll().startingAt(reembedResumeFromId) { it.id }) { store(it, keepUnembedded = false) }
        attempt.resumeFromId?.let { reembedResumeFromId = it }
        return attempt.finish()
    }

    /** First id the last [embedMissing] did not attempt; the next call starts there. */
    @Volatile
    private var embedMissingResumeFromId: String? = null

    /** Embeds the propositions with no vector; see [PropositionRepository.embedMissing]. */
    override fun embedMissing(): PropositionReembedReport {
        val embedder = embeddingService ?: return PropositionReembedReport(propositions = 0, indexRecreated = false)
        val attempt = embedWaiting(propositions.values, embeddings, embeddings, embedMissingResumeFromId, embedder, propositions::get)
        attempt.resumeFromId?.let { embedMissingResumeFromId = it }
        return attempt.finish()
    }

    /**
     * Opens an opt-in read-only view. Each call through it requires a host-supplied spec and budget.
     * The view also implements scoped vector search when this repository has an embedder.
     */
    @ApiStatus.Experimental
    fun scopedReads(): ScopedReads = embeddingService?.let { embedder ->
        LocalScopedReads.withVectors({ propositions.values }, embedder::embed, embeddings, embeddings::get)
    } ?: LocalScopedReads { propositions.values }

    override val luceneSyntaxNotes: String
        get() = "no lucene support"

    /** Vector search only works when an embedder was supplied; otherwise the type claims it but can't. */
    override val supportsVector: Boolean get() = embeddingService != null

    /**
     * Embeds BEFORE storing, as [JsonFilePropositionRepository] does: a failing embedder throws
     * with nothing changed, rather than leaving the proposition stored beside a missing or stale
     * vector that vector search would then silently disagree with.
     *
     * With `keepUnembedded`, a failing embedder does not stop the save: the proposition is stored
     * without a vector (a vector of its previous text is dropped) and [embedMissing] embeds it later.
     */
    override fun save(proposition: Proposition): Proposition = store(proposition, keepUnembedded)

    private fun store(proposition: Proposition, keepUnembedded: Boolean): Proposition {
        val embedding = embeddingService?.vectorForSave(proposition, keepUnembedded, logger)
        synchronized(embeddings) {
            val previous = propositions.put(proposition.id, proposition)
            if (embeddingService != null) embeddings.recordSaved(proposition, previous?.text, embedding)
        }
        return proposition
    }

    override fun findById(id: String): Proposition? = propositions[id]

    override fun findByEntity(entityIdentifier: RetrievableIdentifier): List<Proposition> =
        propositions.values.filter { proposition ->
            proposition.mentions.any { it.resolvedId == entityIdentifier.id }
        }

    override fun findSimilar(textSimilaritySearchRequest: TextSimilaritySearchRequest): List<Proposition> =
        findSimilarWithScores(textSimilaritySearchRequest).map { it.match }

    override fun findSimilarWithScores(
        textSimilaritySearchRequest: TextSimilaritySearchRequest,
    ): List<SimilarityResult<Proposition>> {
        if (propositions.isEmpty()) return emptyList()

        val embedder = embeddingService ?: run {
            logger.debug("Vector search requested but no embedder is configured; returning empty results")
            return emptyList()
        }
        val queryEmbedding = embedder.embed(textSimilaritySearchRequest.query)
        val minSimilarity = textSimilaritySearchRequest.similarityThreshold

        return propositions.values
            .mapNotNull { prop ->
                val propEmbedding = embeddings[prop.id] ?: return@mapNotNull null
                val similarity = cosineSimilarity(queryEmbedding, propEmbedding)
                if (similarity >= minSimilarity) SimilarityResult(match = prop, score = similarity) else null
            }
            .sortedByDescending { it.score }
            .take(textSimilaritySearchRequest.topK)
    }

    override fun findSimilarWithScores(
        textSimilaritySearchRequest: TextSimilaritySearchRequest,
        query: PropositionQuery,
    ): List<SimilarityResult<Proposition>> {
        if (propositions.isEmpty()) return emptyList()

        val embedder = embeddingService ?: run {
            logger.debug("Vector search requested but no embedder is configured; returning empty results")
            return emptyList()
        }
        val queryEmbedding = embedder.embed(textSimilaritySearchRequest.query)
        val minSimilarity = textSimilaritySearchRequest.similarityThreshold

        // Pre-filter propositions before computing similarities. Delegates to the same shared
        // predicate as query() so the vector pre-filter honours every filter the composable query
        // does (temporal windows, effective-confidence, importance, trust) — not just a subset.
        // One evaluation instant for the whole pre-filter, so every candidate is judged against the same now.
        val asOf = query.effectiveConfidenceAsOf ?: Instant.now()
        val candidates = propositions.values.filter { query.matchesFilters(it, asOf) }

        return candidates
            .mapNotNull { prop ->
                val propEmbedding = embeddings[prop.id] ?: return@mapNotNull null
                val similarity = cosineSimilarity(queryEmbedding, propEmbedding)
                if (similarity >= minSimilarity) SimilarityResult(match = prop, score = similarity) else null
            }
            .sortedByDescending { it.score }
            .take(textSimilaritySearchRequest.topK)
    }

    override fun findClusters(
        similarityThreshold: ZeroToOne,
        topK: Int,
        query: PropositionQuery,
    ): List<Cluster<Proposition>> {
        val candidates = query(query)
        val candidateIds = candidates.map { it.id }.toSet()

        return candidates.mapNotNull { anchor ->
            val anchorEmbedding = embeddings[anchor.id] ?: return@mapNotNull null

            val similar = candidates
                .filter { it.id != anchor.id && anchor.id < it.id }
                .mapNotNull { other ->
                    val otherEmbedding = embeddings[other.id] ?: return@mapNotNull null
                    val score = cosineSimilarity(anchorEmbedding, otherEmbedding)
                    if (score >= similarityThreshold) SimilarityResult(match = other, score = score) else null
                }
                .sortedByDescending { it.score }
                .take(topK)

            if (similar.isNotEmpty()) Cluster(anchor = anchor, similar = similar) else null
        }.sortedByDescending { it.similar.size }
    }

    private fun cosineSimilarity(a: FloatArray, b: FloatArray): Double {
        require(a.size == b.size) { "Vectors must have the same dimension" }

        var dotProduct = 0.0
        var normA = 0.0
        var normB = 0.0

        for (i in a.indices) {
            dotProduct += a[i] * b[i]
            normA += a[i] * a[i]
            normB += b[i] * b[i]
        }

        val denominator = kotlin.math.sqrt(normA) * kotlin.math.sqrt(normB)
        return if (denominator == 0.0) 0.0 else dotProduct / denominator
    }

    override fun findByStatus(status: PropositionStatus): List<Proposition> =
        propositions.values.filter { it.status == status }

    override fun findByGrounding(chunkId: String): List<Proposition> =
        propositions.values.filter { chunkId in it.grounding }

    override fun findByMinLevel(minLevel: Int): List<Proposition> =
        propositions.values.filter { it.level >= minLevel }

    override fun findByContextId(contextId: ContextId): List<Proposition> =
        propositions.values.filter { it.contextId == contextId }

    override fun findAll(): List<Proposition> = propositions.values.toList()

    override fun delete(id: String): Boolean = synchronized(embeddings) {
        embeddings.remove(id)
        propositions.remove(id) != null
    }

    /**
     * What this store held for some ids at one moment. A null value means the id was absent.
     *
     * @param propositions The proposition each id held, or null when the id was absent.
     * @param embeddings The embedding each id held, or null when it had none.
     */
    internal class Snapshot internal constructor(
        internal val propositions: Map<String, Proposition?>,
        internal val embeddings: Map<String, FloatArray?>,
    )

    /**
     * Records what this store holds for [ids], so [restore] can put it back.
     *
     * @param ids The ids to record. An id the store does not hold is recorded as absent.
     * @return The proposition and embedding each id holds now.
     */
    internal fun snapshot(ids: Collection<String>): Snapshot {
        val distinct = ids.distinct()
        return Snapshot(
            propositions = distinct.associateWith { propositions[it] },
            embeddings = distinct.associateWith { embeddings[it] },
        )
    }

    /**
     * Puts back what [snapshot] recorded for each of its ids and leaves every other id alone.
     *
     * An id that was absent is removed from both maps. An id that was present gets its proposition
     * back, and its embedding back or removed when it had none. The maps are written directly, so
     * the embedding service is never called.
     *
     * @param snapshot What to put back, as returned by [snapshot].
     */
    internal fun restore(snapshot: Snapshot): Unit = synchronized(embeddings) {
        snapshot.propositions.forEach { (id, proposition) ->
            if (proposition == null) {
                embeddings.remove(id)
                propositions.remove(id)
            } else {
                propositions[id] = proposition
                val embedding = snapshot.embeddings[id]
                if (embedding == null) embeddings.remove(id) else embeddings[id] = embedding
            }
        }
    }

    override fun count(): Int = propositions.size

    // ========================================================================
    // Provenance management
    // ========================================================================

    /**
     * Takes a whole collapse's fold off in one atomic step, honouring
     * [ProvenanceSubtractionCapable]'s contract.
     *
     * `ConcurrentHashMap.compute` holds the bin for this id while the remapping function runs, and
     * every other write here goes through the same map, so a concurrent [addProvenance] or [save]
     * on this proposition waits its turn. Whichever of the two lands first, both effects are on the
     * proposition when they finish.
     *
     * Handing back null for an absent id also leaves the map alone, so a proposition another writer
     * has deleted stays deleted. Embeddings are keyed on text, which a subtraction never changes,
     * so the embedding cache needs no attention here.
     */
    override fun subtractFoldedEvidence(
        propositionId: String,
        provenanceRefs: List<String>,
        grounding: Collection<String>,
        sourceIds: Collection<String>,
    ): Proposition? =
        propositions.compute(propositionId) { _, current ->
            if (current == null) {
                null
            } else {
                val updated = current.withoutFoldedEvidence(
                    groundingToRemove = grounding.toList(),
                    provenanceRefsToRemove = provenanceRefs,
                    sourceIdsToRemove = sourceIds.toList(),
                )
                val nothingMatched = updated.grounding == current.grounding &&
                    updated.provenanceEntries == current.provenanceEntries &&
                    updated.sourceIds == current.sourceIds
                if (nothingMatched) current else updated
            }
        }

    /**
     * Appends evidence in one atomic step, so an entry added while a [subtractProvenance] is in
     * flight survives it.
     *
     * The base contract's default reads through [findById] and writes through [save], which leaves
     * a window where a subtraction running alongside can replace the append away. Both operations
     * go through `compute` here, which closes it — and makes the pair testable under real threads.
     */
    override fun addProvenance(propositionId: String, entries: List<ProvenanceEntry>): Proposition? =
        propositions.compute(propositionId) { _, current ->
            current?.withProvenanceEntries(entries)
        }

    /**
     * Clear all propositions and cached embeddings. Useful for testing.
     */
    fun clear(): Unit = synchronized(embeddings) {
        propositions.clear()
        embeddings.clear()
    }
}
