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

import com.embabel.dice.common.DiceMetadataKeys
import com.embabel.dice.projection.prolog.PrologEngine
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.PropositionStatus
import com.embabel.dice.spi.AuthorityResolver
import com.embabel.dice.spi.ConflictDetector
import com.embabel.dice.spi.ConflictType
import com.embabel.dice.temporal.TemporalMetadata
import org.jetbrains.annotations.ApiStatus
import org.slf4j.LoggerFactory
import java.time.Instant

/**
 * Which side of a standing change holds, what kind of conflict it is, and what decided it.
 *
 * A side that holds makes the change a supersession ([ConflictType.WorldProgression] or
 * [ConflictType.Revision]); an open change is a conflict ([ConflictType.Contradiction] or
 * [ConflictType.Custom]), both propositions staying active until something resolves it.
 *
 * @property holds which side holds, or [Holds.OPEN]
 * @property conflictType the kind of conflict, recorded on the revision result
 * @property resolvedBy what decided, as text kept on the incoming proposition under
 *   [com.embabel.dice.common.DiceMetadataKeys.RESOLVED_BY]
 */
@ApiStatus.Experimental
data class StandingResolution(
    val holds: Holds,
    val conflictType: ConflictType,
    val resolvedBy: String,
) {

    /** Which side of a standing change holds. */
    enum class Holds {
        /** The incoming proposition holds; the stored one is superseded. */
        INCOMING,

        /** The stored proposition holds; the incoming one is kept as superseded (it was older). */
        STORED,

        /** Neither yet: both stay active, the incoming one linked as contradicting the stored. */
        OPEN,
    }

    init {
        require(resolvedBy.isNotBlank()) { "a resolution must say what resolved it" }
        val supersedes = conflictType == ConflictType.WorldProgression || conflictType == ConflictType.Revision
        require(supersedes == (holds != Holds.OPEN)) {
            "$holds does not go with $conflictType: a side that holds supersedes, an open change conflicts"
        }
    }

    companion object {

        /** The incoming proposition holds. */
        @JvmStatic
        @JvmOverloads
        fun incomingHolds(resolvedBy: String, conflictType: ConflictType = ConflictType.WorldProgression) =
            StandingResolution(Holds.INCOMING, conflictType, resolvedBy)

        /** The stored proposition holds; the incoming one is kept as superseded. */
        @JvmStatic
        @JvmOverloads
        fun storedHolds(resolvedBy: String, conflictType: ConflictType = ConflictType.WorldProgression) =
            StandingResolution(Holds.STORED, conflictType, resolvedBy)

        /** Neither holds yet: the change stays open as a conflict. */
        @JvmStatic
        @JvmOverloads
        fun open(resolvedBy: String, conflictType: ConflictType = ConflictType.Contradiction) =
            StandingResolution(Holds.OPEN, conflictType, resolvedBy)
    }
}

private val logger = LoggerFactory.getLogger(StandingChangeResolver::class.java)

/** A Prolog atom that needs no quotes. */
private val PLAIN_ATOM = Regex("[a-z][a-zA-Z0-9_]*")

/**
 * Decides which side of a standing change holds: two propositions that say the same thing, where the
 * incoming one says it stands differently ("Jonas proposes Malerbetrieb Nord", then "Jonas agrees to
 * Malerbetrieb Nord").
 *
 * A standing change is never a reinforcement and never written over the stored proposition. The
 * reviser stores the incoming proposition as its own, linked to the stored one, so the chain keeps
 * every standing with its source and time, and asks this strategy which link holds:
 *
 * - [StandingResolution.Holds.INCOMING]: the stored proposition becomes
 *   [com.embabel.dice.proposition.PropositionStatus.SUPERSEDED] and the incoming one lists it in
 *   `temporal.supersedes`.
 * - [StandingResolution.Holds.STORED]: the incoming proposition is stored as superseded and the stored
 *   one lists it in `temporal.supersedes`.
 * - [StandingResolution.Holds.OPEN]: both stay active and the incoming one lists the stored one in
 *   `temporal.contradicts`, for the contradiction-resolution pass, a later run or a person.
 *
 * A pinned proposition, stored or incoming, is never superseded: a change that would supersede it stays open.
 *
 * Several strategies are well known. [DEFAULT] leaves every change open; it suits a debate, where both
 * positions are kept. [NEWEST] lets the newer statement hold, as in a conversation that moves on.
 * [of] adapts a [ConflictDetector], [byClassifier] asks a [PropositionReviser] (wrap it in an
 * [AgreeingPropositionReviser] to ask until several answers agree), and [byRules] asks a Prolog rule
 * base. [unlessOutranked] stops a lower authority from overriding a higher one, as a subordinate
 * cannot override a manager.
 */
@ApiStatus.Experimental
fun interface StandingChangeResolver {

    /**
     * Decides which side holds.
     *
     * @param stored the stored proposition
     * @param incoming the new proposition, whose standing differs
     * @return the decision and what made it
     */
    fun resolve(stored: Proposition, incoming: Proposition): StandingResolution

    /**
     * This resolver, except that a side of lower authority never holds over one of higher authority:
     * the change stays open instead. Authority is [AuthorityResolver]'s tier, a lower ordinal ranking
     * higher.
     *
     * @param authority how authoritative each proposition's source is
     * @return the guarded resolver
     */
    fun unlessOutranked(authority: AuthorityResolver): StandingChangeResolver = StandingChangeResolver { stored, incoming ->
        val decided = resolve(stored, incoming)
        val (winner, loser) = when (decided.holds) {
            StandingResolution.Holds.INCOMING -> incoming to stored
            StandingResolution.Holds.STORED -> stored to incoming
            StandingResolution.Holds.OPEN -> return@StandingChangeResolver decided
        }
        val winnerTier = authority.resolve(winner)
        val loserTier = authority.resolve(loser)
        if (winnerTier.ordinal > loserTier.ordinal) {
            StandingResolution.open("${decided.resolvedBy}; outranked: $winnerTier cannot override $loserTier")
        } else {
            decided
        }
    }

    companion object {

        /** Leaves every standing change open, both propositions active: nothing is decided for anyone. */
        @JvmField
        val DEFAULT: StandingChangeResolver = StandingChangeResolver { _, _ -> StandingResolution.open("open") }

        /**
         * The newer statement holds, as a conversation moves on. Each side's time is its
         * `temporal.observedAt`, else its `temporal.validFrom`, else when its content was last revised
         * (the same order [com.embabel.dice.spi.TemporalConflictDetector] uses). On a tie the incoming
         * one holds; an incoming statement strictly older than the stored one (mail read late) is kept
         * as superseded. Recorded as [ConflictType.WorldProgression].
         */
        @JvmField
        val NEWEST: StandingChangeResolver = StandingChangeResolver { stored, incoming ->
            if (timeOf(incoming).isBefore(timeOf(stored))) {
                StandingResolution.storedHolds("newest: incoming is older than stored")
            } else {
                StandingResolution.incomingHolds("newest: incoming is not older than stored")
            }
        }

        /**
         * A [ConflictDetector] as a resolver: [ConflictType.Revision] and [ConflictType.WorldProgression]
         * let the incoming proposition hold; any other type leaves the change open.
         *
         * @param name what the resolution records as having decided
         * @param detector the detector, asked with the incoming proposition first
         * @return the resolver
         */
        @JvmStatic
        fun of(name: String, detector: ConflictDetector): StandingChangeResolver = StandingChangeResolver { stored, incoming ->
            when (val type = detector.detect(incoming, stored)) {
                ConflictType.Revision, ConflictType.WorldProgression -> StandingResolution.incomingHolds("$name: $type", type)
                ConflictType.Contradiction, is ConflictType.Custom -> StandingResolution.open("$name: $type", type)
            }
        }

        /**
         * Asks a reviser how the two relate ([PropositionReviser.classify], which shows the model both
         * standings). [PropositionRelation.CONTRADICTORY] leaves the change open as contested. IDENTICAL,
         * SIMILAR or GENERALIZES say the same matter moved on, and [NEWEST] then decides which side holds.
         * The reviser asks only about a pair [isStandingChange] already found to be the same claim, so the
         * prompt's answer for it is IDENTICAL; SIMILAR or GENERALIZES are read as a looser answer about the
         * same pair, not as a different claim. No answer, UNRELATED, or a failure leaves it open. The relation, and the classifier's reasoning
         * (an [AgreeingPropositionReviser] puts its votes there), are recorded.
         *
         * @param reviser the classifier
         * @return the resolver
         */
        @JvmStatic
        fun byClassifier(reviser: PropositionReviser): StandingChangeResolver = StandingChangeResolver { stored, incoming ->
            val answer = try {
                reviser.classify(incoming, listOf(stored)).firstOrNull { it.proposition.id == stored.id }
            } catch (e: Exception) {
                logger.warn("Standing-change classifier failed; left open: {}", e.message)
                return@StandingChangeResolver StandingResolution.open("classifier: failed (${e.javaClass.simpleName})")
            }
            if (answer == null) return@StandingChangeResolver StandingResolution.open("classifier: no answer")
            val said = "classifier: ${answer.relation}" + (answer.reasoning?.let { " ($it)" } ?: "")
            when (answer.relation) {
                PropositionRelation.IDENTICAL, PropositionRelation.SIMILAR, PropositionRelation.GENERALIZES -> {
                    val newest = NEWEST.resolve(stored, incoming)
                    newest.copy(resolvedBy = "$said; ${newest.resolvedBy}")
                }
                PropositionRelation.CONTRADICTORY, PropositionRelation.UNRELATED -> StandingResolution.open(said)
            }
        }

        /**
         * Asks a Prolog rule base. The goal is `goal(Incoming, Stored)` with each side's standing word
         * as an atom (`unsaid` when none was said), in lower case and quoted when it is no plain atom
         * (`'überprüft'`): true lets the incoming proposition hold. Rules name an application's own
         * words as they are stored ([com.embabel.dice.proposition.PropositionStanding.word]: `ruled_out`). Otherwise
         * `goal(Stored, Incoming)` is asked, and true lets the stored one hold. Neither leaves the
         * change open. For example:
         *
         * ```prolog
         * supersedes_standing(agreed, proposed).
         * supersedes_standing(declined, proposed).
         * supersedes_standing(done, agreed).
         * supersedes_standing(_, asked).
         * ```
         *
         * @param engine the rule base
         * @param goal the name of the two-place goal
         * @return the resolver
         */
        @JvmStatic
        @JvmOverloads
        fun byRules(engine: PrologEngine, goal: String = DEFAULT_RULE_GOAL): StandingChangeResolver {
            require(Regex("[a-z][a-zA-Z0-9_]*").matches(goal)) { "Not a Prolog atom: $goal" }
            return StandingChangeResolver { stored, incoming ->
                val i = wordOf(incoming)
                val s = wordOf(stored)
                when {
                    engine.query("$goal($i, $s)") -> StandingResolution.incomingHolds("rules: $goal($i, $s)")
                    engine.query("$goal($s, $i)") -> StandingResolution.storedHolds("rules: $goal($s, $i)")
                    else -> StandingResolution.open("rules: neither $goal($i, $s) nor $goal($s, $i)")
                }
            }
        }

        /** The goal [byRules] asks unless told another. */
        @JvmField
        val DEFAULT_RULE_GOAL: String = "supersedes_standing"

        /** The standing's word as a Prolog atom, quoted when it is no plain atom ('überprüft'); `unsaid` for none. */
        private fun wordOf(p: Proposition): String {
            val word = p.standing?.word ?: return "unsaid"
            return if (PLAIN_ATOM.matches(word)) word else "'${word.replace("'", "\\'")}'"
        }

        /** When [p] was said: its `temporal.observedAt`, else its `temporal.validFrom`, else its content revision. */
        internal fun timeOf(p: Proposition): Instant =
            p.temporal?.observedAt ?: p.temporal?.validFrom ?: p.contentRevised
    }
}

/** Whether [incoming] says a standing [stored] does not (`standing` set and different). */
internal fun saysAnotherStanding(stored: Proposition, incoming: Proposition): Boolean =
    incoming.standing != null && incoming.standing != stored.standing

/**
 * Whether [incoming], met with [stored], is a standing change: the one rule, shared by every path that
 * starts one ([LlmPropositionReviser]'s canonical match, auto-merge, classification and batch, and
 * [com.embabel.dice.projection.memory.DefaultMemoryConsolidator]).
 *
 * Different standings are different claims, linked as a chain only when they are the same claim:
 * [incoming] says a standing [stored] does not, and either the two have the same words
 * ([canonicalPropositionText] equal) or a classifier called them IDENTICAL ([identical]). A claim
 * only SIMILAR, or matched on embedding score alone, is a different claim: it is never linked to
 * [stored] and never retires it, as two unrelated claims would not.
 *
 * @param stored the stored proposition
 * @param incoming the new proposition
 * @param identical whether a classifier called the two IDENTICAL
 */
internal fun isStandingChange(stored: Proposition, incoming: Proposition, identical: Boolean): Boolean =
    saysAnotherStanding(stored, incoming) &&
        (identical || canonicalPropositionText(stored.text) == canonicalPropositionText(incoming.text))

/**
 * Stores [incoming] as a standing change of [stored]: its own proposition, linked to [stored] as this
 * resolver decides. The one mechanism for a standing change, shared by [LlmPropositionReviser] and
 * [com.embabel.dice.projection.memory.DefaultMemoryConsolidator], each asking [isStandingChange]
 * first. A pinned proposition, stored or
 * incoming, is never superseded: a decision that would supersede it stays open. What decided is kept
 * on the incoming proposition under [DiceMetadataKeys.RESOLVED_BY]. The stored standing is never changed.
 *
 * @param stored the stored proposition
 * @param incoming the new proposition, whose standing differs
 * @return the contradiction that links the two: [RevisionResult.Contradicted.original] is the stored
 *   side and [RevisionResult.Contradicted.new] the incoming side, each as it is to be saved
 */
internal fun StandingChangeResolver.chainStandingChange(
    stored: Proposition,
    incoming: Proposition,
): RevisionResult.Contradicted {
    val decided = resolve(stored, incoming).let {
        when {
            stored.pinned && it.holds == StandingResolution.Holds.INCOMING ->
                StandingResolution.open("${it.resolvedBy}; stored is pinned")
            incoming.pinned && it.holds == StandingResolution.Holds.STORED ->
                StandingResolution.open("${it.resolvedBy}; incoming is pinned")
            else -> it
        }
    }
    val recorded = incoming.withMetadataValue(DiceMetadataKeys.RESOLVED_BY, decided.resolvedBy)
    logger.debug(
        "Standing change {} -> {} ({}): {}",
        stored.standing, incoming.standing, decided.holds, decided.resolvedBy,
    )
    return when (decided.holds) {
        StandingResolution.Holds.INCOMING -> RevisionResult.Contradicted(
            stored.withStatus(PropositionStatus.SUPERSEDED),
            recorded.linked(supersedes = stored.id),
            decided.conflictType,
        )
        StandingResolution.Holds.STORED -> RevisionResult.Contradicted(
            stored.linked(supersedes = incoming.id),
            recorded.withStatus(PropositionStatus.SUPERSEDED),
            decided.conflictType,
        )
        StandingResolution.Holds.OPEN -> RevisionResult.Contradicted(
            stored,
            recorded.linked(contradicts = stored.id),
            decided.conflictType,
        )
    }
}

/** This proposition with one more id in its temporal supersedes or contradicts list. */
private fun Proposition.linked(supersedes: String? = null, contradicts: String? = null): Proposition {
    val t = temporal ?: TemporalMetadata()
    return withTemporal(
        t.copy(
            supersedes = if (supersedes == null || supersedes in t.supersedes) t.supersedes else t.supersedes + supersedes,
            contradicts = if (contradicts == null || contradicts in t.contradicts) t.contradicts else t.contradicts + contradicts,
        )
    )
}
