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
package com.embabel.dice.projection.memory.collector

import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.LiveStandings
import com.embabel.dice.spi.CollectorSignalScore

/**
 * Small shared helpers for the signal scorers in this package.
 */

/**
 * Stable ids for a proposition's entity mentions: the resolved id when the mention was linked to
 * a known entity, otherwise a `type:span` fallback so two unresolved mentions of "the same" thing
 * still compare equal.
 */
internal fun mentionIds(p: Proposition): Set<String> =
    p.mentions.map { it.resolvedId ?: "${it.type}:${it.span}" }.toSet()

/** A proposition's text, lower-cased and trimmed, so surface comparisons ignore case and padding. */
internal fun normalizedText(p: Proposition): String = p.text.trim().lowercase()

/**
 * Jaccard overlap of two sets: shared members over combined members, in 0..1. Two empty sets
 * score 0, not 1 — there's no positive evidence of overlap, just an absence of data on both
 * sides. Callers that want "no data" to mean something different (e.g. abstain rather than 0)
 * need to check emptiness themselves before calling this.
 *
 * This is a set-based Jaccard for domain IDs (entities, groundings, sources), deliberately not
 * [org.apache.commons.text.similarity.JaccardSimilarity]. That class is character-level over
 * CharSequences and treats empty/empty as 1.0 (maximal similarity); this one scores pre-built
 * domain-id sets and interprets empty/empty as no-evidence (score 0) because both sides being
 * absent of any mention, grounding, or source material is simply not comparable.
 */
internal fun jaccard(a: Set<*>, b: Set<*>): Double {
    val intersection = a.intersect(b).size
    val union = a.size + b.size - intersection
    return if (union == 0) 0.0 else intersection.toDouble() / union
}

/**
 * Whether two propositions may be folded as one claim by the duplicate sweep: when their standings
 * agree, by [com.embabel.dice.proposition.PropositionStanding.keyOf], the key the graph store's dedup
 * uses too, or when one says none and [live] lets it support the other ([LiveStandings.sameClaim]).
 * The same words proposed and agreed are two claims while both are live; once a standing chain
 * supersedes one of them, it is no longer a sweep candidate (the sweep reads ACTIVE propositions
 * only), so it keeps its standing and its link.
 *
 * @param live the live standings of the sweep's context
 */
internal fun sameStanding(a: Proposition, b: Proposition, live: LiveStandings): Boolean = live.sameClaim(a, b)

/**
 * A zero-weight veto for a pair that are not one claim ([sameStanding]), or null when they are. Built
 * in to both duplicate strategies rather than offered as a scorer, so no configuration can fold two
 * claims. Zero weight, like [PolarityVetoSignalScorer]'s, so the recorded score still shows what the
 * other signals thought of the pair.
 *
 * @param live the live standings of the sweep's context
 * @param oneClaim whether the sweep takes the pair as one claim, by default [sameStanding]; false
 *   for a pair [sameStanding] allows records a veto too, as when one that says none joins only one
 *   of the standings it could support
 */
internal fun standingVeto(
    a: Proposition,
    b: Proposition,
    live: LiveStandings,
    oneClaim: Boolean = sameStanding(a, b, live),
): CollectorSignalScore? =
    if (oneClaim) {
        null
    } else {
        CollectorSignalScore(
            signal = STANDING_SIGNAL,
            score = 0.0,
            weight = 0.0,
            veto = true,
            explanation = if (sameStanding(a, b, live)) {
                "no standing said, and joined to one standing at most: ${standingWord(a)} and ${standingWord(b)}"
            } else if (a.standing == null || b.standing == null) {
                "no standing said beside an open chain: ${standingWord(a)} and ${standingWord(b)}"
            } else {
                "different standings: ${standingWord(a)} and ${standingWord(b)}"
            },
        )
    }

/** The signal name the standing veto is recorded under. */
internal const val STANDING_SIGNAL = "standing"

private fun standingWord(p: Proposition): String = p.standing?.word ?: "unsaid"
