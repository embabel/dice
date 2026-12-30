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
import com.embabel.dice.proposition.LiveStandings
import com.embabel.dice.proposition.PropositionStanding
import com.embabel.dice.proposition.StandingStage
import com.embabel.dice.proposition.StandingVocabulary
import com.embabel.dice.proposition.PropositionStatus
import org.jetbrains.annotations.ApiStatus
import org.slf4j.LoggerFactory
import java.text.Normalizer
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
 * @param standingResolver decides which side of a standing change holds (see [StandingChangeResolver]);
 *   by default every change stays open
 *
 * ## Standing changes
 *
 * Different standings are different claims, linked as a chain only when they are the same claim. A new
 * proposition that is the same claim as a stored one (the same canonical words, or classified
 * IDENTICAL) but says a standing the stored one does not (`standing` set and different) is never a
 * merge or reinforcement: the stored standing is never changed. The new proposition is stored as its
 * own, linked to the stored one, and the result is a [RevisionResult.Contradicted] whose conflict type
 * and links [standingResolver] decides: supersession (`temporal.supersedes`, the superseded side
 * [PropositionStatus.SUPERSEDED]) or an open conflict (`temporal.contradicts`, both active). The
 * incoming proposition records what decided under [DiceMetadataKeys.RESOLVED_BY]. A pinned
 * proposition, stored or incoming, is never superseded. [reviseAll] decides as [revise] in turn does
 * (see there): a proposition with the same words as an earlier one of the batch and another standing
 * is linked to the one the batch left holding for those words; the same words in a standing already
 * said, or with none after none, are dropped as duplicates. Where several stored propositions match, one with the new
 * proposition's own standing is taken first, so repeating a standing reinforces its own link; among
 * the same words, the one said last (`temporal.observedAt`, else `validFrom`, else the content
 * revision; ties by id) comes next, whatever order the store lists them in.
 *
 * A claim only SIMILAR, or matched on embedding score alone, is a different claim: in another standing
 * it is neither reinforced nor linked, and the stored proposition is never retired by it. Auto-merge
 * takes only a candidate of the new proposition's own standing (or, for one that says none, as below);
 * one in another standing with other words goes on to the classifier, where only IDENTICAL links it.
 * A SIMILAR candidate of the new proposition's own standing is reinforced as before; with none, the new
 * proposition is stored as its own. [isStandingChange] is the one rule.
 *
 * ## No standing said
 *
 * A new proposition that says no standing never changes a stored standing. It supports (merges into
 * or reinforces) a stated proposition only when that is the only live standing for its words: the
 * one claim said about them, or the one a chain left holding once it collapsed. While a chain is open
 * (two or more `ACTIVE` standings for the same words, the batch's own included), it joins no side:
 * it may still merge into a proposition that says none, and is otherwise stored as its own. The same
 * rule decides in [reviseAll], the duplicate sweep and session consolidation.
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
    private val standingResolver: StandingChangeResolver = StandingChangeResolver.DEFAULT,
) : PropositionReviser, SimilarityCutoff {

    /** The constructor as it was before [standingResolver], kept so code compiled against it still links. */
    constructor(
        llmOptions: LlmOptions,
        ai: Ai,
        topK: Int,
        similarityThreshold: Double,
        minSimilarityForReinforce: Double,
        decayK: Double,
        autoMergeThreshold: Double,
        classifyBatchSize: Int,
        entityOverlapFilter: Boolean,
        classifyLlmOptions: LlmOptions?,
        trustScorer: TrustScorer?,
        authorityResolver: AuthorityResolver?,
        conflictDetector: ConflictDetector?,
    ) : this(
        llmOptions = llmOptions, ai = ai, topK = topK, similarityThreshold = similarityThreshold,
        minSimilarityForReinforce = minSimilarityForReinforce, decayK = decayK,
        autoMergeThreshold = autoMergeThreshold, classifyBatchSize = classifyBatchSize,
        entityOverlapFilter = entityOverlapFilter, classifyLlmOptions = classifyLlmOptions,
        trustScorer = trustScorer, authorityResolver = authorityResolver, conflictDetector = conflictDetector,
        standingResolver = StandingChangeResolver.DEFAULT,
    )

    companion object {

        /** Statuses a candidate leaves the run with once an earlier result retired it. */
        private val RETIRED = setOf(PropositionStatus.CONTRADICTED, PropositionStatus.SUPERSEDED)

        /** The first element whose proposition has [new]'s standing, else the first. */
        private fun <T> List<T>.sameStandingFirst(new: Proposition, of: (T) -> Proposition): T? =
            firstOrNull { of(it).standing == new.standing } ?: firstOrNull()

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
     * Canonicalize proposition text for cheap string comparison.
     * Strips case, punctuation, and extra whitespace so that
     * "Claudia Carter has been at Meridian Labs for about 3 years."
     * matches "Claudia Carter has been at Meridian Labs for about 3 years"
     * without an LLM call.
     */
    private fun canonicalize(text: String): String = canonicalPropositionText(text)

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
     * Strategy that decides which side of a standing change holds. Unset, every change stays open
     * ([StandingChangeResolver.DEFAULT]).
     */
    @ApiStatus.Experimental
    fun withStandingResolver(resolver: StandingChangeResolver): LlmPropositionReviser =
        copy(standingResolver = resolver)

    /**
     * Whether [new] may meet [candidate] at all, as a merge, a reinforcement or a standing change. When
     * [new] says a standing: [candidate]'s own, or another only when that is a standing change
     * ([isStandingChange]: the same words, or [identical], a classification of IDENTICAL); a SIMILAR
     * claim or an embedding match in another standing is a different claim, passed by as an unrelated
     * one would be. When [new] says none: as [LiveStandings.mayFoldInto] allows ([live] null when no
     * candidate says a standing, and then any may).
     */
    private fun mayJoin(new: Proposition, candidate: Proposition, live: LiveStandings?, identical: Boolean): Boolean =
        if (new.standing != null) {
            !saysAnotherStanding(candidate, new) || isStandingChange(candidate, new, identical)
        } else {
            live == null || live.mayFoldInto(new, candidate)
        }

    /**
     * Stores a standing change as its own proposition linked to the stored one, as [standingResolver]
     * decides (see [chainStandingChange]). The stored standing is never changed.
     *
     * @param original the stored proposition
     * @param incoming the new proposition, whose standing differs
     * @return the contradiction that links the two
     */
    private fun standingChange(original: Proposition, incoming: Proposition): RevisionResult.Contradicted =
        standingResolver.chainStandingChange(original, incoming)

    /**
     * Merges [new] into [original] when [identical], else reinforces it, or, when [new] says a
     * standing [original] does not, stores it as a standing change instead. Callers pass only a
     * candidate [mayJoin] allows, so another standing here is always the same claim.
     */
    private fun mergeOrChain(original: Proposition, new: Proposition, identical: Boolean): RevisionResult = when {
        saysAnotherStanding(original, new) -> standingChange(original, new)
        identical -> RevisionResult.Merged(original, scoreUnlessUnchanged(original, mergePropositions(original, new)))
        else -> RevisionResult.Reinforced(original, scoreUnlessUnchanged(original, reinforceProposition(original, new)))
    }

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
     * Revises [propositions] as [revise] would, one after another, each result saved before the next,
     * with fewer model calls: the same words are deduplicated first, the fast paths (canonical match,
     * auto-merge) run without a model, and the rest are classified together, [classifyBatchSize] to a
     * call. For standings the store ends as [revise] in turn leaves it: the same propositions `ACTIVE`
     * or `SUPERSEDED`, with the same standings, the same `temporal.supersedes` and
     * `temporal.contradicts` links between the same claims, and the same grounding in each holder.
     * Every decision is [revise]'s own, taken against a run view that shows each earlier result: the
     * copies it produced, and the propositions it added to every query by text. A proposition whose
     * fast path could depend on one still waiting for the classifier (the same words as it or one of
     * its candidates, or a proposition one of them may change) waits until those are classified.
     *
     * Two differences, both documented and deliberate:
     * - Similarity searches (embedding and classifier) do not see the propositions this batch adds, as
     *   they are not stored yet; the same words (canonical text) do find them. So a proposition of the
     *   batch in other words is never linked as a standing change to one the same batch added, nor
     *   reinforced into it: the classifier is never shown the pair. Each is kept as its own, as with
     *   two batches revised before either was saved.
     * - The same words said again in a standing already said in the batch, or with none after none,
     *   are dropped before anything is revised, with their grounding, and have no result. A later
     *   proposition of the same words in another standing is linked to the one the batch left holding.
     */
    override fun reviseAll(
        propositions: List<Proposition>,
        repository: PropositionRepository,
    ): List<RevisionResult> {
        // 1. Canonical text dedup within the batch. The same words said again in a standing already
        // said, or with none after none, are a duplicate.
        val seen = mutableMapOf<String, MutableSet<String>>()
        val deduped = propositions.filter {
            seen.getOrPut(canonicalize(it.text)) { mutableSetOf() }.add(PropositionStanding.keyOf(it.standing))
        }
        val dropped = propositions.size - deduped.size
        if (dropped > 0) {
            logger.info("Batch dedup: dropped {} of {} propositions with identical canonical text and standing", dropped, propositions.size)
        }

        // 2. Each proposition takes revise's own decision against a run view that shows every earlier
        // result: the copies it produced, and the propositions it added, found by text (not by
        // similarity: they are not stored yet). One that needs the classifier waits, so several are
        // classified in one call; a later one whose fast path could depend on one waiting is held
        // back until they are classified, so it decides on what revise would see.
        val inRun = InRunPropositions.over(repository)
        val results = arrayOfNulls<RevisionResult>(deduped.size)
        val pending = mutableListOf<Pair<Int, PendingClassification>>()

        fun classifyPending() {
            if (pending.isEmpty()) return
            logger.info(
                "Batch classify: {} of {} propositions need LLM (batch size {})",
                pending.size, deduped.size, classifyBatchSize
            )
            // classifyBatch records each result in the run view as it goes.
            for ((i, result) in classifyBatch(pending.map { it.second }, inRun).withIndex()) {
                results[pending[i].first] = result
            }
            pending.clear()
        }

        try {
            for ((index, prop) in deduped.withIndex()) {
                var outcome = retrieveAndFastPath(prop, inRun)
                if (pending.isNotEmpty() && dependsOnPending(prop, outcome, pending.map { it.second }, inRun)) {
                    classifyPending()
                    outcome = retrieveAndFastPath(prop, inRun)
                }
                when (outcome) {
                    is RevisionResult -> results[index] = outcome.also { recordInRun(inRun, it) }
                    is PendingClassification -> pending.add(index to outcome)
                }
            }
            // 3. Classify what is still waiting.
            classifyPending()
        } finally {
            inRun.forgetBorn()
        }
        return results.map { checkNotNull(it) }
    }

    /**
     * Whether [prop], whose fast path gave [outcome] now, could decide otherwise once [pending] are
     * classified, as [revise] in turn would see them: its words are the words of one waiting or of
     * one's candidate (which a waiting result may add, retire, reinforce or link); its outcome
     * touches a proposition a waiting one may change, or one with such words; or it says no standing
     * beside a live stated proposition of its words while one waiting says a standing, whose link may
     * open or settle a chain the rule for no standing reads (see [LiveStandings]).
     */
    private fun dependsOnPending(
        prop: Proposition,
        outcome: Any,
        pending: List<PendingClassification>,
        repository: PropositionRepository,
    ): Boolean {
        val words = HashSet<String>()
        val ids = HashSet<String>()
        for (item in pending) {
            words += canonicalize(item.newProposition.text)
            for (candidate in item.candidates) {
                words += canonicalize(candidate.text)
                ids += candidate.id
            }
        }
        if (canonicalize(prop.text) in words) return true
        val touched = when (outcome) {
            is RevisionResult.Merged -> listOf(outcome.original)
            is RevisionResult.Reinforced -> listOf(outcome.original)
            is RevisionResult.Contradicted -> listOf(outcome.original)
            is RevisionResult.Generalized -> outcome.generalizes
            else -> emptyList()
        }
        if (touched.any { it.id in ids || canonicalize(it.text) in words }) return true
        if (prop.standing != null || pending.none { it.newProposition.standing != null }) return false
        val key = canonicalize(prop.text)
        return repository.query(PropositionQuery(contextId = prop.contextId, statuses = setOf(PropositionStatus.ACTIVE)))
            .any { it.standing != null && canonicalize(it.text) == key }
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
        val live = LiveStandings.of(contextProps)
        val canonicalMatches = contextProps.filter { canonicalize(it.text) == newCanonical }
        // The same words in several live standings: its own standing first, else the one said last, so the
        // choice does not hang on the store's order (a batch's run view lists its own after the stored ones).
        val canonicalMatch = canonicalMatches
            .filter { mayJoin(newProposition, it, live, identical = true) }
            .sortedWith(compareByDescending<Proposition> { StandingChangeResolver.timeOf(it) }.thenBy { it.id })
            .sameStandingFirst(newProposition) { it }
        if (canonicalMatch != null) {
            val original = repository.findById(canonicalMatch.id) ?: canonicalMatch
            logger.debug("Canonical text match: {}", newProposition.text.take(60))
            return mergeOrChain(original, newProposition, identical = true)
        }
        if (canonicalMatches.isNotEmpty()) {
            // The same words, said with no standing, beside an open chain of standings: it joins no side.
            logger.debug("No standing said beside an open chain; kept as its own: {}", newProposition.text.take(60))
            return RevisionResult.New(scoreAndCache(newProposition))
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

        // Fast path 3: auto-merge at high embedding similarity. A score alone never makes a standing
        // change: a candidate in another standing with other words is left to the classifier.
        val topCandidate = similarWithScores
            .filter { it.score >= autoMergeThreshold && mayJoin(newProposition, it.match, live, identical = false) }
            .sameStandingFirst(newProposition) { it.match }
        if (topCandidate != null) {
            val original = repository.findById(topCandidate.match.id) ?: topCandidate.match
            logger.debug(
                "Auto-merge (embedding score {} >= {}): {}",
                topCandidate.score, autoMergeThreshold, newProposition.text.take(60)
            )
            return mergeOrChain(original, newProposition, identical = true)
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
                    ) + standingOf(item.newProposition),
                    "candidates" to item.candidates.mapIndexed { idx, p ->
                        mapOf(
                            "id" to idx.toString(),
                            "text" to p.text,
                            "confidence" to p.effectiveConfidence(),
                        ) + standingOf(p)
                    },
                )
            }

            val response = ai
                .withLlm(effectiveClassifyLlm)
                .withId("classify-propositions-batch")
                .creating(BatchClassificationResponse::class.java)
                .fromTemplate(
                    "dice/classify_propositions_batch",
                    mapOf("items" to itemsData) + standingsFlag(chunk.flatMap { listOf(it.newProposition) + it.candidates }),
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
                    allResults.add(RevisionResult.New(scoreAndCache(item.newProposition)).also { recordInRun(repository, it) })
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
     * starts from the copy this one produced and finds by text what this one added.
     */
    private fun recordInRun(repository: PropositionRepository, result: RevisionResult) {
        (repository as? InRunPropositions)?.let {
            it.record(result)
            it.recordBorn(result)
        }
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
        // contradicted or superseded it since, and then it is no longer a candidate.
        val classified = if (repository is InRunPropositions) {
            candidateClassifications.filter { repository.findById(it.proposition.id)?.status !in RETIRED }
        } else {
            candidateClassifications
        }
        // A proposition that says no standing joins a stated one only as the rule for no standing allows.
        val live = if (newProposition.standing == null && classified.any { it.proposition.standing != null }) {
            LiveStandings.inContext(repository, newProposition.contextId, emptyList())
        } else {
            null
        }
        // IDENTICAL is the same claim, so another standing is a standing change; SIMILAR is a different
        // claim, so one in another standing is passed by: no link, no reinforcement.
        val identical = classified
            .filter { it.relation == PropositionRelation.IDENTICAL && mayJoin(newProposition, it.proposition, live, identical = true) }
            .sameStandingFirst(newProposition) { it.proposition }
        val contradictory = classified.find { it.relation == PropositionRelation.CONTRADICTORY }
        val generalizes = classified.filter { it.relation == PropositionRelation.GENERALIZES }
        val mostSimilar = classified
            .filter {
                it.relation == PropositionRelation.SIMILAR && it.similarity >= minSimilarityForReinforce &&
                    mayJoin(newProposition, it.proposition, live, identical = false)
            }
            .sortedByDescending { it.similarity }
            .sameStandingFirst(newProposition) { it.proposition }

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
                logger.debug("Merged: {} + {}", original.text, newProposition.text)
                mergeOrChain(original, newProposition, identical = true)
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
                logger.debug("Reinforced: {} with {}", original.text, newProposition.text)
                mergeOrChain(original, newProposition, identical = false)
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
            ) + standingOf(p)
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
                    ) + standingOf(newProposition),
                    "candidates" to candidateData,
                ) + standingsFlag(listOf(newProposition) + candidates),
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

    /** The standing entry of a proposition's prompt data, or nothing when none was said, so such a prompt is as before. */
    private fun standingOf(p: Proposition): Map<String, Any> =
        p.standing?.let { mapOf("standing" to it.word) } ?: emptyMap()

    /**
     * The prompt's standings guidance, present only when some proposition says a standing, so a prompt
     * without one is as before. See [standingsGuide].
     */
    private fun standingsFlag(propositions: List<Proposition>): Map<String, Any> =
        standingsGuide(propositions.mapNotNull { it.standing })?.let { mapOf("standings" to it) } ?: emptyMap()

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

/**
 * What the classify prompts say about the standings they show, or null when they show none. With mail's
 * words only ([StandingVocabulary.DEFAULT]), it is mail's own guidance. With an
 * application's own words, it lists each word shown with its [StandingStage]. Either way it tells the
 * model the rule the reviser links standings by ([isStandingChange]): the same claim at another stage,
 * though its words change with the stage, is IDENTICAL, the standing set aside; a related but different
 * claim is SIMILAR or UNRELATED as usual; stages that cannot both hold are CONTRADICTORY.
 *
 * @param standings the standings shown, in the order shown
 * @return the guidance, or null for none
 */
internal fun standingsGuide(standings: List<PropositionStanding>): String? {
    if (standings.isEmpty()) return null
    if (standings.all { it in StandingVocabulary.DEFAULT }) return MAIL_STANDINGS_GUIDE
    val words = standings.distinct().joinToString { "${it.word} (${it.stage.word})" }
    return "STANDINGS: A \"Standing\" line says where a statement stands: $words. Each word is at a stage: " +
        "open (not yet decided), settled (holds), rejected (said no to) or withdrawn (held once, then taken back). " +
        "The same claim at another stage (open, then settled or rejected; settled, then withdrawn) is IDENTICAL, " +
        "even where its words change with the stage: set the standing aside. A related but different claim " +
        "(another person, amount or thing) is SIMILAR or UNRELATED as usual. Stages that cannot both hold for " +
        "the same claim (settled and rejected) are CONTRADICTORY."
}

/** The guidance for mail's words. */
private const val MAIL_STANDINGS_GUIDE: String =
    "STANDINGS: A \"Standing\" line says where a statement stands (asked, proposed, agreed, declined, " +
        "under_review, done, fact). The same claim at another stage (asked, proposed, agreed, done) is IDENTICAL, " +
        "even where its words change with the stage (\"Jonas proposes Nord\", then \"Jonas chose Nord\"): set the " +
        "standing aside. A related but different claim (another person, amount or thing) is SIMILAR or UNRELATED " +
        "as usual. Standings that cannot both hold for the same claim (agreed and declined) are CONTRADICTORY."

/**
 * Proposition text for cheap comparison: lower case ([Locale.ROOT]), letters, marks and digits only,
 * single spaces. Two texts with the same canonical form are the same words: the one rule for the
 * reviser's canonical match, [com.embabel.dice.proposition.LiveStandings] and the memory
 * consolidator's standing changes.
 *
 * Each character counts by its own Unicode category, before any folding:
 * - A letter, a combining mark or a digit of any script is kept, so "Jörg zahlt" and "Jürg zahlt"
 *   stay apart and a Japanese, Thai or Devanagari text keeps all its words and vowel signs. Kept text
 *   is then NFKC-normalised, which composes ("u" with a combining diaeresis is "ü") and folds the
 *   compatibility forms of letters and digits to their plain forms: full-width Latin and digits,
 *   half-width katakana, ligatures ("ﬁ" is "fi"), superscripts ("m²" is "m2"), circled and Roman
 *   numerals ("①" is "1"). Punctuation that a fold brings in goes like any other: "½" is "12", as
 *   "1/2" is.
 * - A space of any kind (Unicode White_Space: tabs and line breaks, the no-break, ideographic and
 *   next-line characters) separates words like a plain space.
 * - Everything else is dropped: punctuation, symbols, controls and format characters. A symbol is
 *   dropped even where NFKC would spell it as letters ("™" as "tm", "㎏" as "kg", "㈱" as "(株)"),
 *   because folding never decides what a character is. So "Acme™" is "acme", as it always was.
 *
 * Two kinds of character that pass as letters or marks are dropped by name: the modifier letter
 * apostrophe (U+02BC), because it is an apostrophe and ' and ’ are dropped as punctuation, and the
 * variation selectors, because they choose a glyph (an emoji or an ideograph variant), not a word.
 *
 * For ASCII text this is the rule before other scripts were kept: `a-z` and `0-9` stay, ASCII spaces
 * separate words, and every other ASCII character is dropped.
 */
internal fun canonicalPropositionText(text: String): String =
    Normalizer.normalize(text.replace(NOT_A_WORD_CHARACTER, ""), Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT)
        .replace(NOT_A_WORD_CHARACTER, "")
        .replace(SPACES, " ")
        .trim()

/**
 * Anything but a letter, a combining mark, a digit or a space, of any script; and the modifier
 * letter apostrophe and the variation selectors. Applied before NFKC, so a character counts by its
 * own category, and again after, for the punctuation a fold brings in (the fraction slash of "½").
 */
private val NOT_A_WORD_CHARACTER =
    Regex("[^\\p{L}\\p{M}\\p{N}\\p{IsWhite_Space}]|[\\u02BC\\u180B-\\u180D\\u180F\\uFE00-\\uFE0F\\x{E0100}-\\x{E01EF}]")

/** A run of spaces of any kind (Unicode White_Space). */
private val SPACES = Regex("\\p{IsWhite_Space}+")
