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

import com.embabel.dice.proposition.ContentRevisions
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.LiveStandings
import com.embabel.dice.proposition.PropositionStanding
import com.embabel.dice.proposition.PropositionStatus
import com.embabel.dice.proposition.revision.ReinforcementRule
import com.embabel.dice.proposition.revision.StandingChangeResolver
import com.embabel.dice.proposition.revision.canonicalPropositionText
import com.embabel.dice.proposition.revision.chainStandingChange
import com.embabel.dice.proposition.revision.isStandingChange
import com.embabel.dice.proposition.revision.reinforce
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
     * Propositions with different standings ([PropositionStanding.keyOf]) are different claims: a
     * session proposition is never reinforced into, or merged with, a stored one of another standing.
     *
     * @param sessionPropositions Propositions from the current session
     * @param existingPropositions Existing long-term propositions
     * @return Consolidation result with promoted, reinforced, discarded, merged and standing-change propositions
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
 * @property standingChanges Propositions a standing change stores or changes, one entry each, to save:
 *   every session proposition that says the same words as a stored one in another standing, stored as
 *   its own proposition and linked to it, and every stored proposition the change superseded or
 *   linked and that is not already in [reinforced]. Which side holds is the consolidator's
 *   [StandingChangeResolver]'s call, as for [com.embabel.dice.proposition.revision.LlmPropositionReviser].
 */
data class ConsolidationResult @JvmOverloads constructor(
    val promoted: List<Proposition>,
    val reinforced: List<Proposition>,
    val discarded: List<Proposition>,
    val merged: List<PropositionMerge>,
    val standingChanges: List<Proposition> = emptyList(),
) {
    /** Total number of propositions that will be stored */
    val storedCount: Int get() = promoted.size + reinforced.size + merged.size + standingChanges.size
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

/**
 * Default implementation of MemoryConsolidator. It decides, for each session proposition, whether to
 * reinforce a stored one, merge with it, promote the session proposition or discard it.
 *
 * A similarity above 0.9 reinforces the stored proposition. A similarity from `similarityThreshold`
 * up to 0.9 merges the two. Any other session proposition is promoted when its confidence is at or
 * above `promotionThreshold`, and discarded otherwise.
 *
 * Reinforcement raises the stored confidence by `reinforcementBoost`, capped at 1.0, and never
 * lowers it. The session proposition's grounding, provenance entries and source ids are folded in,
 * and the reinforce count goes up by one. Decay and last-accessed time do not change. When the
 * stored proposition already holds all of the session proposition's evidence, it is returned
 * unchanged.
 *
 * Propositions with different standings are different claims ([PropositionStanding.keyOf]: the same
 * words proposed and agreed). Only stored propositions of the session proposition's own standing are
 * matched for reinforcement or merging, and, for a session proposition that says none, a stated one
 * that is the only live standing for its words (or the one a collapsed chain left holding); same
 * standing, or none on both sides, works as before. A session
 * proposition that says a standing and the same words (by canonical text) as an `ACTIVE` stored
 * proposition of another standing, with no match of its own standing, is a standing change, as in
 * [com.embabel.dice.proposition.revision.LlmPropositionReviser]: it is stored as its own proposition,
 * linked to the stored one as [standingResolver] decides, and reported in
 * [ConsolidationResult.standingChanges], whatever its confidence. Several session propositions with
 * those words in further standings are each linked to the one left holding. Any other session
 * proposition of another standing is kept as its own: promoted or discarded as above. This class asks
 * no classifier, so by design only the same words make a standing change here: a later stage in other
 * words is kept as its own, and only the reviser, which can classify it IDENTICAL, links it. A session
 * proposition that says no standing never changes a stored one's standing: beside an open chain (two
 * or more `ACTIVE` standings for its words) it joins no side and is kept as its own, and a merge into
 * a stated one keeps the stated standing. The reviser and both duplicate sweeps hold the same rule.
 * Session propositions are taken in the
 * order they were said (`temporal.observedAt`, else `temporal.validFrom`, else their content revision;
 * ties in list order), so a chain of standing changes comes out the same whatever order they are listed in.
 *
 * @param promotionThreshold 0.0 or greater. A value above 1.0 never promotes.
 * @param similarityThreshold 0.0 or greater. A value above 1.0 never matches.
 * @param reinforcementBoost Added to the stored confidence when a session proposition reinforces it, from 0.0 to 1.0. The result is capped at 1.0.
 * @param standingResolver Decides which side of a standing change holds. Unset, every change stays
 *   open ([StandingChangeResolver.DEFAULT]): both `ACTIVE`, the session proposition listing the
 *   stored one in `temporal.contradicts`.
 * @throws IllegalArgumentException when a threshold is negative or NaN, or the boost is outside 0.0 to 1.0
 */
class DefaultMemoryConsolidator @JvmOverloads constructor(
    private val promotionThreshold: Double = 0.6,
    private val similarityThreshold: Double = 0.7,
    private val reinforcementBoost: Double = 0.1,
    private val standingResolver: StandingChangeResolver = StandingChangeResolver.DEFAULT,
) : MemoryConsolidator {

    init {
        require(promotionThreshold >= 0.0) { "promotionThreshold must be 0.0 or greater, was $promotionThreshold" }
        require(similarityThreshold >= 0.0) { "similarityThreshold must be 0.0 or greater, was $similarityThreshold" }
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
        // gets one entry: reinforcements and standing changes fold into its latest copy, and every
        // session proposition that merges with it joins one merge.
        val storedById = LinkedHashMap<String, Proposition>()
        val latestById = LinkedHashMap<String, Proposition>()
        val mergingById = LinkedHashMap<String, MutableList<Proposition>>()
        val discarded = mutableListOf<Proposition>()
        // Stored propositions a reinforcement changed, and those a standing change touched.
        val reinforcedIds = LinkedHashSet<String>()
        val chainedStoredIds = LinkedHashSet<String>()
        // Stored propositions a standing change in this call superseded: no longer live claims.
        val retired = HashSet<String>()
        // Session propositions stored as standing changes, by id, each as it is to be saved.
        val chainedSession = LinkedHashMap<String, Proposition>()
        // For words a standing change linked in this call, the id of the proposition left holding.
        val holding = HashMap<String, String>()

        // Taken in the order they were said, so a chain of standing changes in one batch comes out
        // the same whatever order the caller lists them in. The sort is stable: ties keep list order.
        for (sessionProp in sessionPropositions.sortedBy { StandingChangeResolver.timeOf(it) }) {
            // Only a stored proposition of the same standing is the same claim, or, for a session
            // proposition that says none, a stated one the rule for no standing lets it support: the
            // only live standing for its words, here or in what this call has stored so far.
            val live = LiveStandings.of(
                existingPropositions.filter { it.id !in retired }.map { latestById[it.id] ?: it } +
                    chainedSession.values + promoted,
            )
            val sameClaim = existingPropositions.filter {
                it.id !in retired && live.mayFoldInto(sessionProp, latestById[it.id] ?: it)
            }
            val similar = findSimilarPropositions(sessionProp, sameClaim)
            val changeOf = if (similar.isEmpty()) standingChangeTarget(sessionProp, existingPropositions, latestById, chainedSession, retired, holding) else null

            when {
                similar.isNotEmpty() -> {
                    // Reinforce or merge with existing
                    val bestMatch = similar.maxByOrNull { it.second }!!.first
                    val similarity = similar.maxOf { it.second }
                    storedById.putIfAbsent(bestMatch.id, bestMatch)

                    if (similarity > 0.9) {
                        // Very similar - reinforce the existing one
                        val current = latestById[bestMatch.id] ?: bestMatch
                        val reinforced = reinforceProposition(current, sessionProp)
                        if (reinforced != current) reinforcedIds.add(bestMatch.id)
                        latestById[bestMatch.id] = reinforced
                    } else {
                        // Somewhat similar - merge them
                        mergingById.getOrPut(bestMatch.id) { mutableListOf() }.add(sessionProp)
                    }
                }

                changeOf != null -> {
                    // The same words in another standing: stored as its own proposition, linked.
                    val (target, stored) = changeOf
                    val change = standingResolver.chainStandingChange(target, sessionProp.copy(status = PropositionStatus.ACTIVE))
                    if (stored) {
                        storedById.putIfAbsent(target.id, existingPropositions.first { it.id == target.id })
                        latestById[target.id] = change.original
                        chainedStoredIds.add(target.id)
                        if (change.original.status == PropositionStatus.SUPERSEDED) retired.add(target.id)
                    } else {
                        chainedSession[target.id] = change.original
                    }
                    chainedSession[change.new.id] = change.new
                    holding[canonicalPropositionText(sessionProp.text)] =
                        if (change.new.status == PropositionStatus.SUPERSEDED) target.id else change.new.id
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
            // The merge takes the stored proposition's reinforced evidence, not a standing change's
            // status and links: those belong to the stored proposition, and the merge is a new claim.
            val stored = storedById.getValue(id)
            val latest = latestById[id]
                ?.let { if (id in chainedStoredIds) it.copy(status = stored.status, temporal = stored.temporal) else it }
                ?: stored
            val sources = listOf(latest) + sessionProps
            PropositionMerge(sources = sources, result = mergePropositions(sources))
        }

        // A stored proposition that no session proposition changed has nothing to save.
        val reinforced = latestById.filter { (id, _) -> id in reinforcedIds }.values.toList()
        val chainedStored = latestById
            .filter { (id, latest) -> id in chainedStoredIds && id !in reinforcedIds && latest != storedById[id] }
            .values

        return ConsolidationResult(
            promoted = promoted,
            reinforced = reinforced,
            discarded = discarded,
            merged = merged,
            standingChanges = chainedStored + chainedSession.values,
        )
    }

    /**
     * The proposition a session proposition is a standing change of, with whether it is a stored one,
     * or null when it is none. Only a session proposition that says a standing changes one, as in the
     * reviser. Words a standing change already linked in this call go to the proposition left
     * holding; otherwise to the first `ACTIVE` stored proposition, not superseded in this call, with
     * the same canonical text. Either way only when its standing differs.
     */
    private fun standingChangeTarget(
        session: Proposition,
        existing: List<Proposition>,
        latestById: Map<String, Proposition>,
        chainedSession: Map<String, Proposition>,
        retired: Set<String>,
        holding: Map<String, String>,
    ): Pair<Proposition, Boolean>? {
        if (session.standing == null) return null
        val words = canonicalPropositionText(session.text)
        val target = holding[words]
            ?.let { id -> latestById[id]?.let { it to true } ?: chainedSession[id]?.let { it to false } }
            ?: existing
                .firstOrNull { it.status == PropositionStatus.ACTIVE && it.id !in retired && canonicalPropositionText(it.text) == words }
                ?.let { (latestById[it.id] ?: it) to true }
            ?: return null
        // The same words, so a standing change exactly when the standing differs ([isStandingChange]).
        return target.takeIf { isStandingChange(it.first, session, identical = false) }
    }

    /**
     * Find existing propositions similar to the given one.
     * Returns pairs of (proposition, similarity score).
     */
    private fun findSimilarPropositions(
        proposition: Proposition,
        existingPropositions: List<Proposition>,
    ): List<Pair<Proposition, Double>> {
        return existingPropositions
            .map { existing -> existing to calculateSimilarity(proposition, existing) }
            .filter { (_, similarity) -> similarity >= similarityThreshold }
            .sortedByDescending { (_, similarity) -> similarity }
    }

    /**
     * Calculate similarity between two propositions.
     * Uses text overlap and entity overlap.
     */
    private fun calculateSimilarity(a: Proposition, b: Proposition): Double {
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
     * Its standing is the one its sources say: a session proposition that says none merging into a
     * stated one keeps the stated standing, whichever is more confident.
     *
     * @param propositions The stored and session propositions to merge
     * @return A new proposition with the average confidence and one timestamp for all four times
     */
    private fun mergePropositions(propositions: List<Proposition>): Proposition {
        val bestProp = propositions.maxByOrNull { it.confidence }!!
        val now = Instant.now()
        return bestProp.copy(
            id = UUID.randomUUID().toString(),
            standing = propositions.mapNotNull { it.standing }.distinct().singleOrNull(),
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
