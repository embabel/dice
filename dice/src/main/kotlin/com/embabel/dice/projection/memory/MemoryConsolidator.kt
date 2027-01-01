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
package com.embabel.dice.projection.memory

import com.embabel.common.ai.model.EmbeddingService
import com.embabel.dice.proposition.ConsecutiveFailureBreaker
import com.embabel.dice.proposition.ContentRevisions
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.PropositionStatus
import com.embabel.dice.proposition.revision.ReinforcementRule
import com.embabel.dice.proposition.revision.reinforce
import com.embabel.dice.proposition.store.cosineSimilarity
import org.slf4j.LoggerFactory
import java.time.Instant
import java.util.*

/**
 * Consolidates session propositions into long-term memory.
 * End-of-session process that decides what to keep, reinforce, or discard.
 */
interface MemoryConsolidator {

    /**
     * Consolidate session propositions into long-term memory.
     *
     * - High importance → promote to long-term
     * - Matches existing → reinforce confidence
     * - Low importance → discard
     *
     * A session proposition whose evidence the stored one already holds leaves it unchanged, and
     * an unchanged stored proposition is not reported as reinforced.
     *
     * @param sessionPropositions Propositions from the current session
     * @param existingPropositions Existing long-term propositions
     * @return Consolidation result with promoted, reinforced, discarded, and merged propositions
     */
    fun consolidate(
        sessionPropositions: List<Proposition>,
        existingPropositions: List<Proposition>,
    ): ConsolidationResult
}

/**
 * Result of memory consolidation.
 *
 * @property promoted Session propositions that became long-term memories
 * @property reinforced Stored propositions that session propositions reinforced, one entry each, with every match's evidence folded in order. A stored proposition that already held all of that evidence is left out.
 * @property discarded Session propositions that were too low importance to keep
 * @property merged Propositions that were merged from multiple sources, one merge for each stored proposition that session propositions merged with
 */
data class ConsolidationResult(
    val promoted: List<Proposition>,
    val reinforced: List<Proposition>,
    val discarded: List<Proposition>,
    val merged: List<PropositionMerge>,
) {
    /** Total number of propositions that will be stored */
    val storedCount: Int get() = promoted.size + reinforced.size + merged.size
}

/**
 * Represents a merge of multiple propositions into one.
 *
 * @property sources The original propositions that were merged
 * @property result The merged proposition
 */
data class PropositionMerge(
    val sources: List<Proposition>,
    val result: Proposition,
)

/** A match above this similarity, by either measure, reinforces the stored proposition instead of merging. */
private const val REINFORCE_ABOVE = 0.9

/** How many texts go to the embedding service in one call. */
private const val EMBEDDING_BATCH_SIZE = 64

/**
 * Default implementation of MemoryConsolidator. It decides, for each session proposition, whether to
 * reinforce a stored one, merge with it, promote the session proposition or discard it.
 *
 * Two propositions are compared by the cosine similarity of their texts' vectors when both have
 * one, so a paraphrase that shares few words still matches and two claims that share most words but
 * mean different things do not. The vectors come from `embeddingService`, which embeds each distinct
 * text of the session and stored propositions once per consolidation, in batches. A proposition has
 * no vector when no embedding service is given, when its text is blank, when its call fails or is
 * skipped after repeated failures, or when its vector is empty or all zeros; a pair with such a proposition is compared by
 * word and entity overlap instead, against `similarityThreshold`.
 *
 * A pair is a match when its similarity reaches the threshold for the measure used:
 * `embeddingSimilarityThreshold` for vectors, `similarityThreshold` for word overlap. A match above
 * 0.9, by either measure, reinforces the stored proposition; any other match merges the two. A
 * session proposition with no match is promoted when its confidence is at or above
 * `promotionThreshold`, and discarded otherwise.
 *
 * Reinforcement raises the stored confidence by `reinforcementBoost`, capped at 1.0, and never
 * lowers it. The session proposition's grounding, provenance entries and source ids are folded in,
 * and the reinforce count goes up by one. Decay and last-accessed time do not change. When the
 * stored proposition already holds all of the session proposition's evidence, it is returned
 * unchanged.
 *
 * @param promotionThreshold 0.0 or greater. A value above 1.0 never promotes.
 * @param similarityThreshold The word-overlap score at which a pair without vectors matches. 0.0 or greater. A value above 1.0 never matches.
 * @param reinforcementBoost Added to the stored confidence when a session proposition reinforces it, from 0.0 to 1.0. The result is capped at 1.0.
 * @param embeddingService Embeds proposition texts for comparison. Null compares every pair by word overlap.
 * @param embeddingSimilarityThreshold The cosine similarity at which a pair with vectors matches. 0.0 or greater; a value above 1.0 never matches.
 *   The default of 0.95 is the cosine at which Dice treats two texts as the same elsewhere (the reviser's auto-merge, the entity
 *   resolver's auto-accept). Common embedding models score two different claims on one topic ("Alice will send the contract",
 *   "Alice sent the contract") at 0.7 to 0.9, and a match below 0.9 merges the two, so a lower value joins different claims.
 *   Cosine scores differ between embedding models, so tune it to the model in use.
 * @throws IllegalArgumentException when a threshold is negative or NaN, or the boost is outside 0.0 to 1.0
 */
class DefaultMemoryConsolidator @JvmOverloads constructor(
    private val promotionThreshold: Double = 0.6,
    private val similarityThreshold: Double = 0.7,
    private val reinforcementBoost: Double = 0.1,
    private val embeddingService: EmbeddingService? = null,
    private val embeddingSimilarityThreshold: Double = 0.95,
) : MemoryConsolidator {

    private val logger = LoggerFactory.getLogger(DefaultMemoryConsolidator::class.java)

    init {
        require(promotionThreshold >= 0.0) { "promotionThreshold must be 0.0 or greater, was $promotionThreshold" }
        require(similarityThreshold >= 0.0) { "similarityThreshold must be 0.0 or greater, was $similarityThreshold" }
        require(embeddingSimilarityThreshold >= 0.0) {
            "embeddingSimilarityThreshold must be 0.0 or greater, was $embeddingSimilarityThreshold"
        }
        require(reinforcementBoost in 0.0..1.0) { "reinforcementBoost must be between 0.0 and 1.0, was $reinforcementBoost" }
    }

    /** A session proposition that matches a stored one gives a fixed confidence lift, capped at 1. */
    private val reinforcementRule = ReinforcementRule(
        confidence = { existing, _ -> (existing.confidence + reinforcementBoost).coerceAtMost(1.0) },
    )

    override fun consolidate(
        sessionPropositions: List<Proposition>,
        existingPropositions: List<Proposition>,
    ): ConsolidationResult {
        val promoted = mutableListOf<Proposition>()
        // Saving two copies of one stored proposition keeps only one, so each stored proposition
        // gets one entry: reinforcements fold into its latest copy, and every session proposition
        // that merges with it joins one merge.
        val storedById = LinkedHashMap<String, Proposition>()
        val latestById = LinkedHashMap<String, Proposition>()
        val mergingById = LinkedHashMap<String, MutableList<Proposition>>()
        val discarded = mutableListOf<Proposition>()
        // With nothing on one side there is no pair to compare, so nothing is embedded.
        val vectors = if (sessionPropositions.isEmpty() || existingPropositions.isEmpty()) emptyMap()
        else vectorsByText(sessionPropositions + existingPropositions)

        for (sessionProp in sessionPropositions) {
            // Find similar existing propositions
            val similar = findSimilarPropositions(sessionProp, existingPropositions, vectors)

            when {
                similar.isNotEmpty() -> {
                    // Reinforce or merge with existing
                    val bestMatch = similar.maxByOrNull { it.second }!!.first
                    val similarity = similar.maxOf { it.second }
                    storedById.putIfAbsent(bestMatch.id, bestMatch)

                    if (similarity > REINFORCE_ABOVE) {
                        // Very similar - reinforce the existing one
                        val current = latestById[bestMatch.id] ?: bestMatch
                        latestById[bestMatch.id] = reinforceProposition(current, sessionProp)
                    } else {
                        // Somewhat similar - merge them
                        mergingById.getOrPut(bestMatch.id) { mutableListOf() }.add(sessionProp)
                    }
                }

                sessionProp.confidence >= promotionThreshold -> {
                    // High confidence, no similar existing - promote to long-term
                    promoted.add(sessionProp.copy(status = PropositionStatus.ACTIVE))
                }

                else -> {
                    // Low confidence, no match - discard
                    discarded.add(sessionProp)
                }
            }
        }

        val merged = mergingById.map { (id, sessionProps) ->
            val sources = listOf(latestById[id] ?: storedById.getValue(id)) + sessionProps
            PropositionMerge(sources = sources, result = mergePropositions(sources))
        }

        return ConsolidationResult(
            promoted = promoted,
            // A stored proposition that no session proposition changed has nothing to save.
            reinforced = latestById.filter { (id, latest) -> latest != storedById[id] }.values.toList(),
            discarded = discarded,
            merged = merged,
        )
    }

    /**
     * Find existing propositions similar to the given one.
     * Returns pairs of (proposition, similarity score), most similar first.
     */
    private fun findSimilarPropositions(
        proposition: Proposition,
        existingPropositions: List<Proposition>,
        vectors: Map<String, FloatArray>,
    ): List<Pair<Proposition, Double>> {
        return existingPropositions
            .mapNotNull { existing -> similarityIfMatch(proposition, existing, vectors)?.let { existing to it } }
            .sortedByDescending { (_, similarity) -> similarity }
    }

    /**
     * The similarity of two propositions when it reaches the threshold for its measure, otherwise null.
     * The cosine of their vectors decides when both have one of the same length; word and entity
     * overlap decides otherwise.
     */
    private fun similarityIfMatch(a: Proposition, b: Proposition, vectors: Map<String, FloatArray>): Double? {
        val aVector = vectors[a.text]
        val bVector = vectors[b.text]
        val (similarity, threshold) = if (aVector != null && bVector != null && aVector.size == bVector.size) {
            cosineSimilarity(aVector, bVector) to embeddingSimilarityThreshold
        } else {
            overlapSimilarity(a, b) to similarityThreshold
        }
        return similarity.takeIf { it >= threshold }
    }

    /**
     * Embeds each distinct text of the given propositions, [EMBEDDING_BATCH_SIZE] texts per call.
     * When a batch call fails, its texts are embedded one call each, so one text the service rejects
     * costs only its own vector. Every call goes through one [ConsecutiveFailureBreaker], so that a
     * dead embedding service costs a few calls, not one timeout per text. A text whose call fails or
     * is skipped, or whose vector is empty or all zeros, is left out, and a blank text is not sent:
     * their propositions are compared by word overlap.
     *
     * @return The vector of each text that has one
     */
    private fun vectorsByText(propositions: List<Proposition>): Map<String, FloatArray> {
        val embedder = embeddingService ?: return emptyMap()
        // A blank text means nothing to compare, and services commonly reject it, failing its whole batch.
        val texts = propositions.map { it.text }.filter { it.isNotBlank() }.distinct()
        val breaker = ConsecutiveFailureBreaker()
        val batchResults = breaker.attemptEach(texts.chunked(EMBEDDING_BATCH_SIZE)) { batch ->
            embedder.embed(batch).also { check(it.size == batch.size) { "${it.size} vectors for ${batch.size} texts" } }
        }
        val results = batchResults.flatMap { (batch, result) ->
            val vectors = result?.getOrNull()
            when {
                vectors != null -> batch.zip(vectors) { text, vector -> text to Result.success(vector) }
                result == null -> batch.map { it to null }
                else -> breaker.attemptEach(batch) { text -> embedder.embed(text) }
            }
        }
        val vectors = results.mapNotNull { (text, result) ->
            result?.getOrNull()?.takeIf { vector -> vector.any { it != 0f } }?.let { text to it }
        }.toMap()
        if (vectors.size < texts.size) {
            val failed = results.count { (_, result) -> result?.isFailure == true }
            val skipped = results.count { (_, result) -> result == null }
            logger.warn(
                "{} of {} text(s) have no vector for consolidation ({} failed, {} not attempted after repeated " +
                    "failures); their propositions are compared by word overlap",
                texts.size - vectors.size, texts.size, failed, skipped,
                results.firstNotNullOfOrNull { (_, result) -> result?.exceptionOrNull() },
            )
        }
        return vectors
    }

    /**
     * Calculate similarity between two propositions from text overlap and entity overlap.
     * Used only when a proposition has no vector.
     */
    private fun overlapSimilarity(a: Proposition, b: Proposition): Double {
        // Text similarity (Jaccard)
        val aWords = a.text.lowercase().split(Regex("\\s+")).toSet()
        val bWords = b.text.lowercase().split(Regex("\\s+")).toSet()
        val textSimilarity = if (aWords.isEmpty() && bWords.isEmpty()) 1.0
        else aWords.intersect(bWords).size.toDouble() / aWords.union(bWords).size

        // Entity overlap
        val aEntities = a.mentions.mapNotNull { it.resolvedId }.toSet()
        val bEntities = b.mentions.mapNotNull { it.resolvedId }.toSet()
        val entitySimilarity = if (aEntities.isEmpty() && bEntities.isEmpty()) 0.5
        else if (aEntities.isEmpty() || bEntities.isEmpty()) 0.0
        else aEntities.intersect(bEntities).size.toDouble() / aEntities.union(bEntities).size

        // Weighted combination
        return (textSimilarity * 0.7) + (entitySimilarity * 0.3)
    }

    /**
     * Strengthens an existing proposition with evidence from a session proposition.
     *
     * @param existing The stored proposition
     * @param session The session proposition that backs it up
     * @return The stored proposition when it already holds the evidence, otherwise a reinforced copy
     */
    private fun reinforceProposition(
        existing: Proposition,
        session: Proposition,
    ): Proposition = reinforce(existing, session, reinforcementRule)

    /**
     * Merges similar propositions into one new proposition. The text and fields come from the most
     * confident source, and its grounding, provenance entries and source ids are combined from all sources.
     *
     * @param propositions The stored and session propositions to merge
     * @return A new proposition with the average confidence and one timestamp for all four times
     */
    private fun mergePropositions(propositions: List<Proposition>): Proposition {
        val bestProp = propositions.maxByOrNull { it.confidence }!!
        val now = Instant.now()
        return bestProp.copy(
            id = UUID.randomUUID().toString(),
            confidence = propositions.map { it.confidence }.average(),
            grounding = propositions.flatMap { it.grounding }.distinct(),
            provenanceEntries = propositions.flatMap { it.provenanceEntries }.distinct(),
            sourceIds = propositions.flatMap { it.sourceIds }.distinct(),
            // The merge is a new claim, so it starts without a revision record.
            metadata = ContentRevisions.withoutRecord(bestProp.metadata),
            created = now,
            contentRevised = now,
            metadataRevised = now,
            lastAccessed = now,
        )
    }
}
