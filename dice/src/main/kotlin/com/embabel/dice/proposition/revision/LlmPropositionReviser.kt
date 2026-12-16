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

import com.embabel.agent.api.common.Ai
import com.embabel.common.ai.model.LlmOptions
import com.embabel.common.core.types.SimilarityCutoff
import com.embabel.common.core.types.TextSimilaritySearchRequest
import com.embabel.common.util.trim
import com.embabel.dice.common.DiceMetadataKeys
import com.embabel.dice.spi.AuthorityResolver
import com.embabel.dice.spi.ConflictDetector
import com.embabel.dice.spi.ConflictType
import com.embabel.dice.spi.TrustScorer
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.PropositionQuery
import com.embabel.dice.proposition.PropositionRepository
import com.embabel.dice.proposition.PropositionStatus
import org.slf4j.LoggerFactory
import java.time.Instant
import java.util.Locale

/**
 * Proposition needing LLM classification — produced by [retrieveAndFastPath]
 * when neither canonical match nor auto-merge can resolve it.
 */
internal data class PendingClassification(
    val newProposition: Proposition,
    val candidates: List<Proposition>,
)

/**
 * LLM-based implementation of PropositionReviser.
 * Uses structured output to classify and revise propositions.
 *
 * Example usage:
 * ```kotlin
 * val reviser = LlmPropositionReviser
 *     .withLlm(llmOptions)
 *     .withAi(ai)
 *     .withAutoMergeThreshold(0.95)
 *     .withClassifyBatchSize(15)
 *     .withClassifyLlm(cheaperLlmOptions)  // optional: cheaper model for classification
 * ```
 *
 * A new proposition reinforces a stored one only when it brings evidence the stored one does not
 * hold. When the stored proposition already holds all of its grounding, provenance entries and
 * source ids, the result is still [RevisionResult.Merged] or [RevisionResult.Reinforced]. Its
 * `revised` is the stored proposition unchanged, and no trust score is computed. A proposition
 * that names no source counts as new evidence, unless it has the stored proposition's own id.
 * Without provenance entries, the grounding ids alone identify the source.
 *
 * @param llmOptions LLM configuration
 * @param ai AI service for LLM calls
 * @param topK Number of similar propositions to retrieve for classification
 * @param similarityThreshold Minimum similarity threshold - skip LLM if no candidates above this
 * @param minSimilarityForReinforce Minimum LLM-reported similarity to accept SIMILAR classification (default 0.7)
 * @param decayK Decay constant for time-based confidence reduction
 * @param autoMergeThreshold Embedding similarity at or above which propositions are auto-merged without LLM. Set to 1.1 to disable.
 * @param classifyBatchSize Maximum number of propositions to classify in a single LLM call
 * @param entityOverlapFilter When true, candidates that share no entity mentions with the new proposition are
 *   filtered out before LLM classification. This eliminates UNRELATED candidates cheaply via set intersection
 *   instead of an LLM call. Propositions with no entity mentions bypass this filter.
 * @param classifyLlmOptions Optional separate LLM configuration for classification calls. When null (default),
 *   uses the main [llmOptions]. Classification is a structured categorization task that can often use a
 *   smaller/cheaper model than extraction without loss of quality.
 * @param trustScorer optional policy that computes and caches an advisory trust score on retained propositions;
 *   when null, no score is computed and behaviour is identical to a reviser without trust scoring
 * @param authorityResolver optional policy that resolves a proposition's source-authority tier before scoring;
 *   only consulted when [trustScorer] is set
 * @param conflictDetector optional policy that classifies the nature of a contradiction; when set, the
 *   [RevisionResult.Contradicted] carries the detector's classification instead of the conservative default
 */
data class LlmPropositionReviser(
    private val llmOptions: LlmOptions,
    private val ai: Ai,
    override val topK: Int = 5,
    override val similarityThreshold: Double = 0.5,
    private val minSimilarityForReinforce: Double = 0.7,
    private val decayK: Double = Proposition.DEFAULT_DECAY_K,
    private val autoMergeThreshold: Double = 0.95,
    private val classifyBatchSize: Int = 15,
    private val entityOverlapFilter: Boolean = true,
    private val classifyLlmOptions: LlmOptions? = null,
    private val trustScorer: TrustScorer? = null,
    private val authorityResolver: AuthorityResolver? = null,
    private val conflictDetector: ConflictDetector? = null,
) : PropositionReviser, SimilarityCutoff {

    companion object {

        @JvmStatic
        fun withLlm(llm: LlmOptions): Builder = Builder(llm)

        class Builder(private val llmOptions: LlmOptions) {

            fun withAi(ai: Ai): LlmPropositionReviser =
                LlmPropositionReviser(
                    llmOptions = llmOptions,
                    ai = ai,
                )
        }
    }

    private val logger = LoggerFactory.getLogger(LlmPropositionReviser::class.java)

    /** A similar proposition gives a small confidence lift, capped at 0.95, and slower decay. */
    private val similarRule = ReinforcementRule(
        confidence = { existing, new -> (existing.confidence + new.confidence * 0.1).coerceAtMost(0.95) },
        decayFactor = 0.85,
        touchLastAccessed = true,
    )

    /** An identical proposition gives a larger confidence lift, capped at 0.99, and slower decay still. */
    private val identicalRule = ReinforcementRule(
        confidence = { existing, new -> (existing.confidence + new.confidence * 0.3).coerceAtMost(0.99) },
        decayFactor = 0.7,
        touchLastAccessed = true,
    )

    /** LLM options used for classification calls — falls back to [llmOptions] when [classifyLlmOptions] is null. */
    private val effectiveClassifyLlm: LlmOptions get() = classifyLlmOptions ?: llmOptions

    /**
     * Turns proposition text into a key for cheap string comparison, so two copies of the
     * same sentence match without an LLM call.
     *
     * Case and extra whitespace are ignored, and any Unicode space, such as a non-breaking
     * space, counts as a plain space. Every other character is kept, except punctuation
     * at the edge of a word, which is dropped in two cases:
     * - closing or clause punctuation right before whitespace or the end of the text: closing
     *   brackets and quotes, `.`, `,`, `;`, `:`, `!`, `?`, `"`, `'`, and the full-width marks
     *   `。`, `、`, `，`, `！`, `？`, `：` and `；`. The clause marks of Arabic (`،` `؛` `؟` `۔`),
     *   Devanagari (`।` `॥`) and Ethiopic (`።` `፣` `፤`) are dropped the same way. The one exception is a `'`, `"` or `!`
     *   right after a digit, which is kept because it is a unit or a factorial, as in "6'",
     *   "5\"" and "5!". The rest of that run is still dropped;
     * - opening punctuation right after whitespace or the start of the text: opening brackets
     *   and quotes, `"`, `'`, `¿` and `¡`.
     *
     * So "Alice works at Acme!", "(Alice works at Acme)" and "In 2024, Alice joined Acme" match
     * their plain versions. Punctuation inside a word stays, so signs, `%`, currency symbols,
     * `/`, `-`, `=` and the `.` or `,` in a number keep "-5", "1.5", "5-6", "1/2" and "$5" apart
     * from "5", "15", "56" and "12". Two texts can only share a key when they differ in case,
     * spacing or punctuation at the edge of a word.
     */
    private fun canonicalize(text: String): String {
        // Turn every kind of space into a plain one first, so the edge checks below see real spaces.
        val lower = text.lowercase(Locale.ROOT).replace(anySpaceRun, " ")
        return closingPunctuation.replace(lower) { run ->
            // Only the first mark of a run can sit right after a digit.
            val start = run.range.first
            val afterDigit = start > 0 && Character.isDigit(lower.codePointBefore(start))
            if (afterDigit && run.value[0] in "'\"!") run.value.substring(0, 1) else ""
        }
            .replace(openingPunctuation, "")
            .replace(whitespaceRun, " ")
            .trim()
    }

    /** A run of closing or clause punctuation with whitespace or the end of the text after it. */
    private val closingPunctuation =
        Regex("[\\p{Pe}\\p{Pf}.,;:!?\"'。、，！？：；،؛؟۔।॥።፣፤]+(?!\\S)")

    /** A run of any whitespace or Unicode space separator, such as a non-breaking space. */
    private val anySpaceRun = Regex("[\\s\\p{Z}]+")

    /** A run of opening punctuation with whitespace or the start of the text before it. */
    private val openingPunctuation = Regex("(?<!\\S)[\\p{Ps}\\p{Pi}\"'¿¡]+")

    private val whitespaceRun = Regex("\\s+")

    /**
     * Set the number of similar propositions to retrieve for classification.
     */
    fun withTopK(topK: Int): LlmPropositionReviser =
        copy(topK = topK)

    /**
     * Set the minimum similarity threshold.
     * Candidates below this threshold are skipped (no LLM call).
     */
    fun withSimilarityThreshold(threshold: Double): LlmPropositionReviser =
        copy(similarityThreshold = threshold)

    /**
     * Set the minimum similarity score for SIMILAR classifications to be accepted.
     * If the LLM classifies as SIMILAR but with a score below this threshold,
     * the classification is treated as UNRELATED.
     */
    fun withMinSimilarityForReinforce(threshold: Double): LlmPropositionReviser =
        copy(minSimilarityForReinforce = threshold)

    /**
     * Set the decay constant for time-based confidence reduction.
     */
    fun withDecayK(k: Double): LlmPropositionReviser =
        copy(decayK = k)

    /**
     * Set the auto-merge threshold. Embedding similarity at or above this
     * value causes automatic merging without an LLM call. Set to 1.1 to disable.
     */
    fun withAutoMergeThreshold(threshold: Double): LlmPropositionReviser =
        copy(autoMergeThreshold = threshold)

    /**
     * Set the batch size for LLM classification calls.
     */
    fun withClassifyBatchSize(size: Int): LlmPropositionReviser =
        copy(classifyBatchSize = size)

    /**
     * Enable or disable the entity-overlap pre-filter.
     * When enabled, candidates that share no entity mentions with the new proposition
     * are filtered out before LLM classification, saving LLM calls.
     */
    fun withEntityOverlapFilter(enabled: Boolean): LlmPropositionReviser =
        copy(entityOverlapFilter = enabled)

    /**
     * Set a separate LLM for classification calls. Classification is a structured
     * categorization task (pick from 5 labels) that can use a cheaper/faster model
     * than extraction without loss of quality.
     *
     * Example:
     * ```kotlin
     * val reviser = LlmPropositionReviser
     *     .withLlm(LlmOptions("gpt-4o"))        // extraction model
     *     .withAi(ai)
     *     .withClassifyLlm(LlmOptions("gpt-4o-mini"))  // cheaper for classification
     * ```
     */
    fun withClassifyLlm(llm: LlmOptions): LlmPropositionReviser =
        copy(classifyLlmOptions = llm)

    /**
     * Policy that computes and caches an advisory trust score on retained propositions
     * (New, Merged, Reinforced). When unset, no trust score is computed.
     */
    fun withTrustScorer(scorer: TrustScorer): LlmPropositionReviser =
        copy(trustScorer = scorer)

    /**
     * Policy that resolves a proposition's source-authority tier before trust scoring.
     * Only consulted when a [trustScorer] is also set.
     */
    fun withAuthorityResolver(resolver: AuthorityResolver): LlmPropositionReviser =
        copy(authorityResolver = resolver)

    /**
     * Policy that classifies the nature of a contradiction. When set, a contradicted
     * result carries the detector's [ConflictType] instead of the conservative default.
     */
    fun withConflictDetector(detector: ConflictDetector): LlmPropositionReviser =
        copy(conflictDetector = detector)

    /**
     * Computes and caches an advisory trust score on a retained proposition.
     *
     * Returns [p] unchanged when no [trustScorer] is configured. Otherwise resolves the
     * authority tier (when an [authorityResolver] is set), scores the proposition, and
     * stores the result under [DiceMetadataKeys.TRUST_SCORE] via an administrative metadata
     * copy — which advances `metadataRevised` but never re-anchors the decay clock
     * (`contentRevised`).
     *
     * @param p the proposition to score
     * @param conflictType the conflict this proposition was involved in, or null
     * @return [p] unchanged, or a copy with the trust score cached in its metadata
     */
    private fun scoreAndCache(p: Proposition, conflictType: ConflictType? = null): Proposition {
        val scorer = trustScorer ?: return p
        val tier = authorityResolver?.resolve(p)
        val score = scorer.score(p, tier, conflictType)
        logger.trace("Cached trust score {} on proposition {} (tier={}, conflict={})", score, p.id.take(8), tier, conflictType)
        return p.withMetadataValue(DiceMetadataKeys.TRUST_SCORE, score)
    }

    /**
     * Scores a reinforced or merged proposition, or returns it as it is when reinforcement left
     * the stored proposition unchanged.
     *
     * @param original the stored proposition
     * @param revised what reinforcement returned for it
     * @return [revised] itself when it is [original], otherwise [revised] with its trust score cached
     */
    private fun scoreUnlessUnchanged(original: Proposition, revised: Proposition): Proposition =
        if (revised === original) revised else scoreAndCache(revised)

    /**
     * Revise a batch of propositions, using the fast paths (canonical match and auto-merge)
     * where possible and batching the rest into as few LLM calls as possible.
     *
     * A proposition with the same context id and the same canonical text as an earlier one in
     * the batch is merged into the earlier one before revision. The merged proposition keeps
     * the grounding, provenance entries and source ids of both, in first-seen order, and is
     * revised in the position of the earlier one. It takes the lowest confidence among the
     * copies, so its confidence does not depend on their order, and a high-confidence replay
     * copy can never raise what a low-confidence new copy earns. The merge does not count as
     * a reinforcement. Propositions from different
     * contexts are never merged. There is one result per distinct pair of context id and
     * canonical text, in the order each pair first appears.
     */
    override fun reviseAll(
        propositions: List<Proposition>,
        repository: PropositionRepository,
    ): List<RevisionResult> {
        // 1. Merge copies with the same context and canonical text, keeping the evidence of each
        val byKey = LinkedHashMap<Pair<com.embabel.agent.core.ContextId, String>, Proposition>()
        for (prop in propositions) {
            byKey.merge(prop.contextId to canonicalize(prop.text), prop) { first, later ->
                // Reinforcement skips evidence that carries the stored id, so new evidence must travel under a new id.
                // Only an ACTIVE stored copy gets reinforced; any other keeps its id so it is not saved twice.
                val takesLaterId = repository.findById(first.id)?.status == PropositionStatus.ACTIVE &&
                    repository.findById(later.id) == null
                (if (takesLaterId) first.copy(id = later.id) else first)
                    .withGrounding(later.grounding)
                    .withProvenanceEntries(later.provenanceEntries)
                    .let { it.copy(sourceIds = (it.sourceIds + later.sourceIds).distinct()) }
                    .let {
                        // withConfidence always restarts the decay clock, so only call it when
                        // the later copy actually lowers the confidence.
                        val lowest = minOf(it.confidence, later.confidence)
                        if (lowest != it.confidence) it.withConfidence(lowest) else it
                    }
            }
        }
        val deduped = byKey.values.toList()
        val merged = propositions.size - deduped.size
        if (merged > 0) {
            logger.info("Batch dedup: merged {} of {} propositions into an earlier one with the same context and canonical text", merged, propositions.size)
        }

        // 2. For each proposition: embedding search + fast paths. Each result is revised against
        // the copies earlier results in this call produced, so two propositions that back up the
        // same stored one both keep their evidence.
        val inRun = InRunPropositions.over(repository)
        val results = mutableListOf<Pair<Int, RevisionResult>>()
        val pending = mutableListOf<Pair<Int, PendingClassification>>()

        for ((index, prop) in deduped.withIndex()) {
            when (val outcome = retrieveAndFastPath(prop, inRun)) {
                is RevisionResult -> results.add(index to outcome.also(inRun::record))
                is PendingClassification -> pending.add(index to outcome)
            }
        }

        // 3. Batch classify remaining propositions
        if (pending.isNotEmpty()) {
            logger.info(
                "Batch classify: {} of {} propositions need LLM (batch size {})",
                pending.size, deduped.size, classifyBatchSize
            )
            val pendingItems = pending.map { it.second }
            val batchResults = classifyBatch(pendingItems, inRun)
            for ((i, result) in batchResults.withIndex()) {
                results.add(pending[i].first to result)
            }
        }

        // Return in original order
        return results.sortedBy { it.first }.map { it.second }
    }

    /**
     * Retrieve candidates and attempt fast-path resolution.
     * Returns a [RevisionResult] if resolved, or a [PendingClassification] if LLM is needed.
     */
    internal fun retrieveAndFastPath(
        newProposition: Proposition,
        repository: PropositionRepository,
    ): Any {
        // Fast path 1: exact canonical text match — runs before vector search
        // because it's cheaper (no embedding call) and catches duplicates that
        // vector indexes miss due to eventual consistency / index lag.
        val newCanonical = canonicalize(newProposition.text)
        val contextProps = repository.query(
            PropositionQuery(
                contextId = newProposition.contextId,
                statuses = setOf(PropositionStatus.ACTIVE),
            )
        )
        val canonicalMatch = contextProps.find { canonicalize(it.text) == newCanonical }
        if (canonicalMatch != null) {
            val original = repository.findById(canonicalMatch.id) ?: canonicalMatch
            val merged = mergePropositions(original, newProposition)
            logger.debug("Canonical text match: {}", newProposition.text.take(60))
            return RevisionResult.Merged(original, scoreUnlessUnchanged(original, merged))
        }

        // Fast path 2: vector similarity search
        val similarWithScores = repository.findSimilarWithScores(
            TextSimilaritySearchRequest(
                query = newProposition.text,
                topK = topK,
                similarityThreshold = similarityThreshold,
            ),
            PropositionQuery(
                contextId = newProposition.contextId,
                statuses = setOf(PropositionStatus.ACTIVE),
            ),
        )

        if (similarWithScores.isEmpty()) {
            logger.debug("New proposition (no canonical or embedding match): {}", newProposition.text)
            return RevisionResult.New(scoreAndCache(newProposition))
        }

        logger.debug(
            "Found {} candidates above {} similarity for: {}",
            similarWithScores.size, similarityThreshold, newProposition.text.take(50)
        )

        // Fast path 3: auto-merge at high embedding similarity
        val topCandidate = similarWithScores.first()
        if (topCandidate.score >= autoMergeThreshold) {
            val original = repository.findById(topCandidate.match.id) ?: topCandidate.match
            val merged = mergePropositions(original, newProposition)
            logger.debug(
                "Auto-merge (embedding score {} >= {}): {}",
                topCandidate.score, autoMergeThreshold, newProposition.text.take(60)
            )
            return RevisionResult.Merged(original, scoreUnlessUnchanged(original, merged))
        }

        // Apply decay for ranking
        val decayed = similarWithScores.map { it.match.withDecayApplied(decayK) }

        // Entity-overlap pre-filter: skip LLM for candidates that share no entities
        // with the new proposition. Only applied when the new proposition has mentions
        // (otherwise we can't determine overlap and must fall through to LLM).
        val candidates = if (entityOverlapFilter && newProposition.mentions.isNotEmpty()) {
            val filtered = decayed.filter { hasEntityOverlap(newProposition, it) }
            val eliminated = decayed.size - filtered.size
            if (eliminated > 0) {
                logger.debug(
                    "Entity-overlap filter eliminated {} of {} candidates for: {}",
                    eliminated, decayed.size, newProposition.text.take(60)
                )
            }
            if (filtered.isEmpty()) {
                logger.debug("All candidates eliminated by entity-overlap filter, treating as new: {}", newProposition.text.take(60))
                return RevisionResult.New(scoreAndCache(newProposition))
            }
            filtered
        } else {
            decayed
        }

        return PendingClassification(newProposition, candidates)
    }

    /**
     * Classify a batch of pending propositions using as few LLM calls as possible.
     * Groups items into chunks of [classifyBatchSize] and makes one LLM call per chunk.
     */
    internal fun classifyBatch(
        items: List<PendingClassification>,
        repository: PropositionRepository,
    ): List<RevisionResult> {
        if (items.isEmpty()) return emptyList()

        // Single item — use the existing single-proposition classify path
        if (items.size == 1) {
            val item = items.first()
            val classified = classify(item.newProposition, item.candidates)
            return listOf(classifiedToResult(item.newProposition, classified, repository).also { recordInRun(repository, it) })
        }

        val allResults = mutableListOf<RevisionResult>()

        for (chunk in items.chunked(classifyBatchSize)) {
            // Build template data for the batch — use integer indices instead of UUIDs
            val itemsData = chunk.map { item ->
                mapOf(
                    "newProposition" to mapOf(
                        "text" to item.newProposition.text,
                        "confidence" to item.newProposition.confidence,
                        "reasoning" to (item.newProposition.reasoning ?: "N/A"),
                    ),
                    "candidates" to item.candidates.mapIndexed { idx, p ->
                        mapOf(
                            "id" to idx.toString(),
                            "text" to p.text,
                            "confidence" to p.effectiveConfidence(),
                        )
                    },
                )
            }

            val response = ai
                .withLlm(effectiveClassifyLlm)
                .withId("classify-propositions-batch")
                .creating(BatchClassificationResponse::class.java)
                .fromTemplate(
                    "dice/classify_propositions_batch",
                    mapOf("items" to itemsData)
                )

            logger.info(
                "Batch classified {} propositions in one LLM call",
                chunk.size,
            )

            // Map batch response back to RevisionResults
            for ((chunkIndex, item) in chunk.withIndex()) {
                val propClassifications = response.propositions
                    .find { it.propositionIndex == chunkIndex }

                if (propClassifications == null) {
                    logger.warn(
                        "No classification returned for batch index {}, treating as new: {}",
                        chunkIndex, item.newProposition.text.take(60)
                    )
                    allResults.add(RevisionResult.New(scoreAndCache(item.newProposition)))
                    continue
                }

                // Map integer indices back to actual candidates
                val classified = propClassifications.classifications.mapNotNull { classification ->
                    val idx = classification.propositionId.toIntOrNull()
                    val candidate = if (idx != null && idx in item.candidates.indices) {
                        item.candidates[idx]
                    } else {
                        logger.warn("Invalid candidate index '{}' in batch classification response", classification.propositionId)
                        return@mapNotNull null
                    }
                    ClassifiedProposition(
                        proposition = candidate,
                        relation = parseRelation(classification.relation),
                        similarity = classification.similarity.coerceIn(0.0, 1.0),
                        reasoning = classification.reasoning,
                    )
                }

                allResults.add(classifiedToResult(item.newProposition, classified, repository).also { recordInRun(repository, it) })
            }
        }

        return allResults
    }

    /**
     * Records [result] on [repository] when it is a run view, so the next result in the batch
     * starts from the copy this one produced.
     */
    private fun recordInRun(repository: PropositionRepository, result: RevisionResult) {
        (repository as? InRunPropositions)?.record(result)
    }

    /**
     * Single-proposition revise — uses [retrieveAndFastPath] then falls back to
     * single-proposition LLM classify for backward compatibility.
     */
    override fun revise(
        newProposition: Proposition,
        repository: PropositionRepository,
    ): RevisionResult {
        return when (val outcome = retrieveAndFastPath(newProposition, repository)) {
            is RevisionResult -> outcome
            is PendingClassification -> {
                val classified = classify(outcome.newProposition, outcome.candidates)
                classifiedToResult(outcome.newProposition, classified, repository)
            }
            else -> RevisionResult.New(scoreAndCache(newProposition))
        }
    }

    /**
     * Convert classified propositions into a RevisionResult.
     */
    internal fun classifiedToResult(
        newProposition: Proposition,
        candidateClassifications: List<ClassifiedProposition>,
        repository: PropositionRepository,
    ): RevisionResult {
        // A candidate was active when it was retrieved. An earlier result in the same run may have
        // contradicted it since, and then it is no longer a candidate.
        val classified = if (repository is InRunPropositions) {
            candidateClassifications.filter { repository.findById(it.proposition.id)?.status != PropositionStatus.CONTRADICTED }
        } else {
            candidateClassifications
        }
        val identical = classified.find { it.relation == PropositionRelation.IDENTICAL }
        val contradictory = classified.find { it.relation == PropositionRelation.CONTRADICTORY }
        val generalizes = classified.filter { it.relation == PropositionRelation.GENERALIZES }
        val mostSimilar = classified
            .filter { it.relation == PropositionRelation.SIMILAR && it.similarity >= minSimilarityForReinforce }
            .maxByOrNull { it.similarity }

        // Log rejected SIMILAR classifications for debugging
        val rejectedSimilar = classified.filter {
            it.relation == PropositionRelation.SIMILAR && it.similarity < minSimilarityForReinforce
        }
        if (rejectedSimilar.isNotEmpty()) {
            logger.debug(
                "Rejected {} SIMILAR classifications with low similarity (< {}): {}",
                rejectedSimilar.size,
                minSimilarityForReinforce,
                rejectedSimilar.map { "${it.proposition.id.take(8)}=${it.similarity}" }
            )
        }

        return when {
            identical != null -> {
                val original = repository.findById(identical.proposition.id)
                    ?: identical.proposition
                val merged = mergePropositions(original, newProposition)
                logger.debug("Merged: {} + {} -> {}", original.text, newProposition.text, merged.text)
                RevisionResult.Merged(original, scoreUnlessUnchanged(original, merged))
            }

            contradictory != null -> {
                val original = repository.findById(contradictory.proposition.id)
                    ?: contradictory.proposition
                // A pinned original is conflict-protected: a contradicting fact never auto-demotes
                // it. Keep it untouched and store the new proposition alongside, leaving the
                // conflict for explicit resolution.
                val contradicted = if (original.pinned) {
                    logger.debug(
                        "Contradiction with pinned original kept intact: {} vs new: {}",
                        original.text, newProposition.text,
                    )
                    original
                } else {
                    val reducedConfidence = (original.confidence * 0.3).coerceAtLeast(0.05)
                    // Accelerate decay so contradicted propositions fade faster
                    val acceleratedDecay = (original.decay + 0.15).coerceAtMost(1.0)
                    logger.debug(
                        "Contradicted: {} (conf: {}, decay: {}) vs new: {}",
                        original.text, reducedConfidence, acceleratedDecay, newProposition.text
                    )
                    original
                        .withConfidence(reducedConfidence)
                        .withStatus(PropositionStatus.CONTRADICTED)
                        .copy(decay = acceleratedDecay, lastAccessed = Instant.now())
                }
                // Contradicted is deliberately NOT trust-scored: it keeps its existing
                // confidence-reduction trajectory. A wired detector refines only its classification.
                val detector = conflictDetector
                if (detector != null) {
                    RevisionResult.Contradicted(
                        contradicted,
                        newProposition,
                        conflictType = detector.detect(newProposition, original),
                    )
                } else {
                    RevisionResult.Contradicted(contradicted, newProposition)
                }
            }

            generalizes.isNotEmpty() -> {
                val generalizedProps = generalizes.map { it.proposition }
                logger.debug(
                    "Generalized: {} generalizes {} existing propositions",
                    newProposition.text, generalizedProps.size
                )
                // The abstraction is newly stored, like New/Merged/Reinforced — score it too, so a
                // trust-ranked retrieval can actually select it. (Generalization is not a conflict.)
                RevisionResult.Generalized(scoreAndCache(newProposition), generalizedProps)
            }

            mostSimilar != null -> {
                val original = repository.findById(mostSimilar.proposition.id)
                    ?: mostSimilar.proposition
                val revised = reinforceProposition(original, newProposition)
                logger.debug("Reinforced: {} -> {}", original.text, revised.text)
                RevisionResult.Reinforced(original, scoreUnlessUnchanged(original, revised))
            }

            else -> {
                logger.debug("New proposition (unrelated): {}", newProposition.text)
                RevisionResult.New(scoreAndCache(newProposition))
            }
        }
    }

    override fun classify(
        newProposition: Proposition,
        candidates: List<Proposition>,
    ): List<ClassifiedProposition> {
        if (candidates.isEmpty()) return emptyList()

        // Use integer indices instead of UUIDs to prevent LLM hallucination of IDs.
        // UUIDs are 36 chars that the LLM can corrupt; integer indices are 1-2 chars.
        val candidateData = candidates.mapIndexed { idx, p ->
            mapOf(
                "id" to idx.toString(),
                "text" to p.text,
                "confidence" to p.effectiveConfidence(),
            )
        }

        val response = ai
            .withLlm(effectiveClassifyLlm)
            .withId("classify-proposition")
            .creating(ClassificationResponse::class.java)
            .fromTemplate(
                "dice/classify_proposition",
                mapOf(
                    "newProposition" to mapOf(
                        "text" to newProposition.text,
                        "confidence" to newProposition.confidence,
                        "reasoning" to (newProposition.reasoning ?: "N/A"),
                    ),
                    "candidates" to candidateData,
                )
            )
        logger.info(
            "Classified proposition {} against {} candidates:\n\t{}",
            trim(s = newProposition.text, max = 60, keepRight = 3),
            candidates.size,
            response.classifications.joinToString { "${it.propositionId}=${it.relation}" }
        )

        // Map integer indices back to actual candidates
        return response.classifications.mapNotNull { classification ->
            val idx = classification.propositionId.toIntOrNull()
            val candidate = if (idx != null && idx in candidates.indices) {
                candidates[idx]
            } else {
                logger.warn("Invalid candidate index '{}' in classification response, skipping", classification.propositionId)
                return@mapNotNull null
            }
            ClassifiedProposition(
                proposition = candidate,
                relation = parseRelation(classification.relation),
                similarity = classification.similarity.coerceIn(0.0, 1.0),
                reasoning = classification.reasoning,
            )
        }
    }

    /**
     * Check whether two propositions share at least one entity mention,
     * using resolved IDs when available and falling back to case-insensitive span comparison.
     * Returns true if either proposition has no mentions (can't determine overlap).
     */
    internal fun hasEntityOverlap(a: Proposition, b: Proposition): Boolean {
        if (a.mentions.isEmpty() || b.mentions.isEmpty()) return true
        for (mentionA in a.mentions) {
            for (mentionB in b.mentions) {
                if (mentionA.resolvedId != null && mentionB.resolvedId != null) {
                    if (mentionA.resolvedId == mentionB.resolvedId) return true
                } else if (mentionA.span.equals(mentionB.span, ignoreCase = true)) {
                    return true
                }
            }
        }
        return false
    }

    private fun parseRelation(relation: String): PropositionRelation =
        when (relation.uppercase()) {
            "IDENTICAL" -> PropositionRelation.IDENTICAL
            "SIMILAR" -> PropositionRelation.SIMILAR
            "CONTRADICTORY" -> PropositionRelation.CONTRADICTORY
            "GENERALIZES" -> PropositionRelation.GENERALIZES
            else -> PropositionRelation.UNRELATED
        }

    /**
     * Reinforces the stored proposition with one that states the same thing. Confidence rises by
     * three tenths of the new proposition's confidence up to 0.99 and never falls. Decay is
     * multiplied by 0.7. The new proposition's grounding, provenance entries and source ids are
     * folded in and the reinforce count goes up by one. The stored text is kept. When the stored
     * proposition already holds all of the new one's evidence it is returned unchanged.
     *
     * @param existing the stored proposition
     * @param new the proposition that states the same thing
     * @return the reinforced copy of [existing], or [existing] itself when nothing new arrives
     */
    private fun mergePropositions(existing: Proposition, new: Proposition): Proposition =
        reinforce(existing, new, identicalRule)

    /**
     * Reinforces the stored proposition with a similar one. Confidence rises by one tenth of the
     * new proposition's confidence up to 0.95 and never falls. Decay is multiplied by 0.85. The new
     * proposition's grounding, provenance entries and source ids are folded in and the reinforce
     * count goes up by one. The stored text is kept. When the stored proposition already holds all
     * of the new one's evidence it is returned unchanged.
     *
     * @param existing the stored proposition
     * @param new the similar proposition
     * @return the reinforced copy of [existing], or [existing] itself when nothing new arrives
     */
    private fun reinforceProposition(existing: Proposition, new: Proposition): Proposition =
        reinforce(existing, new, similarRule)
}
