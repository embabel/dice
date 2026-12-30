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
package com.embabel.dice.proposition

import com.embabel.agent.core.ContextId
import com.embabel.dice.proposition.revision.canonicalPropositionText

/**
 * The live standings of a set of propositions, by their words, and the one rule for a proposition that
 * says no standing. The reviser, its batch dedup, both duplicate sweeps and session consolidation all
 * ask it, so they cannot drift apart.
 *
 * Propositions with different standings are different claims ([PropositionStanding.keyOf]); only a
 * proposition that says none may support one that says one. It does when the stated proposition is the
 * only live standing for its words: the one claim said about them, or the one a standing chain left
 * holding once it collapsed. While a chain is open, two or more live standings for the same words, or
 * a standing change still open in other words (`temporal.contradicts` joining two live propositions
 * that say standings: the reviser links two with different words only when a classifier called them
 * IDENTICAL, the same claim), the unsaid proposition supports no side: it stays its own, and folds only
 * with others that say none.
 *
 * Live means [PropositionStatus.ACTIVE]; the words are the canonical text, as the reviser's canonical
 * match compares them.
 */
internal class LiveStandings private constructor(
    private val keysByWords: Map<String, Set<String>>,
    private val liveById: Map<String, Proposition>,
    private val contradictedBy: Map<String, List<Proposition>>,
) {

    /** How many live standings the words of [p] have. */
    fun standingsFor(p: Proposition): Int = keysByWords[canonicalPropositionText(p.text)]?.size ?: 0

    /** Whether the words of [p] are in an open chain: two or more live standings for them. */
    fun isOpen(p: Proposition): Boolean = standingsFor(p) >= 2

    /**
     * Whether [unsaid], which says no standing, may support [stated], which says one: [stated] is live
     * (`ACTIVE`; one a chain superseded is held by another), is no side of an open chain between
     * standings (its words have another live standing, or it is linked by `temporal.contradicts` to a
     * live proposition that says one, as a standing change left open in other words is), and
     * [unsaid]'s own words are in no open chain. A link to one that says none does not hold it back:
     * that one may support it too. False when [unsaid] says a standing or [stated] says none.
     */
    fun maySupport(unsaid: Proposition, stated: Proposition): Boolean =
        unsaid.standing == null && stated.standing != null && stated.status == PropositionStatus.ACTIVE &&
            !isOpen(stated) && linked(stated).none { it.standing != null } && !isOpen(unsaid)

    /** The live propositions other than [p] linked to it by `temporal.contradicts`, either way. */
    private fun linked(p: Proposition): List<Proposition> =
        (p.temporal?.contradicts.orEmpty().mapNotNull { liveById[it] } + contradictedBy[p.id].orEmpty()).filter { it.id != p.id }

    /**
     * Whether [a] and [b] are the same claim: the same standing ([PropositionStanding.keyOf]), or one says
     * none and may support the other ([maySupport]).
     */
    fun sameClaim(a: Proposition, b: Proposition): Boolean =
        PropositionStanding.keyOf(a.standing) == PropositionStanding.keyOf(b.standing) ||
            maySupport(a, b) || maySupport(b, a)

    /**
     * Whether [p] may fold into [target]: it says [target]'s standing, or says none and may support it.
     * A proposition that says a standing never folds into one that says another, or none.
     */
    fun mayFoldInto(p: Proposition, target: Proposition): Boolean =
        PropositionStanding.keyOf(p.standing) == PropositionStanding.keyOf(target.standing) || maySupport(p, target)

    /**
     * Whether [p] is a side of an open chain: it is `ACTIVE`, says a standing, and either its words have
     * another live standing ([isOpen]) or it is linked by `temporal.contradicts`, either way, to a live
     * proposition, one of the two saying a standing. A chain is settled once one side is no longer
     * `ACTIVE` (superseded, contradicted) and the link no longer joins two live propositions. A
     * proposition that says no standing beside an open chain is on no side, so it is not in it.
     */
    fun inOpenChain(p: Proposition): Boolean {
        if (p.status != PropositionStatus.ACTIVE) return false
        if (p.standing != null && isOpen(p)) return true
        return linked(p).any { it.standing != null || p.standing != null }
    }

    companion object {

        /**
         * The live standings among [propositions]: those [PropositionStatus.ACTIVE] that say a standing,
         * with the `ACTIVE` ones' contradiction links. The same proposition given twice, by id, counts
         * once, its last copy winning.
         */
        fun of(propositions: Iterable<Proposition>): LiveStandings {
            val live = propositions.associateBy { it.id }.values.filter { it.status == PropositionStatus.ACTIVE }
            return LiveStandings(
                keysByWords = live
                    .filter { it.standing != null }
                    .groupBy({ canonicalPropositionText(it.text) }, { PropositionStanding.keyOf(it.standing) })
                    .mapValues { it.value.toSet() },
                liveById = live.associateBy { it.id },
                contradictedBy = live
                    .flatMap { q -> q.temporal?.contradicts.orEmpty().map { it to q } }
                    .groupBy({ it.first }, { it.second }),
            )
        }

        /**
         * The live standings of [contextId] in [store], with [alsoLive] (a batch not saved yet, a
         * sweep's candidate snapshot), whose copies win. A chain whose other side is in the store but
         * not in [alsoLive] is still seen as open.
         */
        fun inContext(store: PropositionStore, contextId: ContextId, alsoLive: Iterable<Proposition>): LiveStandings =
            of(store.query(PropositionQuery.forContextId(contextId).withStatus(PropositionStatus.ACTIVE)) + alsoLive)
    }
}
