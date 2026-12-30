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

import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.PropositionRepository
import org.jetbrains.annotations.ApiStatus
import org.slf4j.LoggerFactory

/**
 * One answer in an agreement loop.
 *
 * @property vote the vote's place in the loop, from 0
 * @property voter the index of the reviser that answered, in [AgreeingPropositionReviser]'s list
 * @property relation what it answered for the candidate, or null when it gave no answer for it or failed
 * @property similarity the similarity it gave, or null with no answer
 * @property failure the failure's type and message (at most [AgreeingPropositionReviser.MAX_FAILURE_CHARS]
 *   characters of it, since it is kept in the accepted classification's reasoning) when the reviser threw, else null
 */
@ApiStatus.Experimental
data class ClassificationVote(
    val vote: Int,
    val voter: Int,
    val relation: PropositionRelation?,
    val similarity: Double? = null,
    val failure: String? = null,
)

/**
 * How an agreement loop ended for one candidate.
 *
 * @property proposition the new proposition being classified
 * @property candidate the candidate it was classified against
 * @property votes every vote cast for the candidate, in order
 * @property agreed the relation enough votes agreed on, or null when the loop left it open
 */
@ApiStatus.Experimental
data class AgreementOutcome(
    val proposition: Proposition,
    val candidate: Proposition,
    val votes: List<ClassificationVote>,
    val agreed: PropositionRelation?,
) {
    /** True when no relation won enough votes: the conflict is left for later or a person. */
    val isOpen: Boolean get() = agreed == null
}

/** Told how each agreement loop ended, with every vote, for a log or an audit. */
@ApiStatus.Experimental
fun interface AgreementListener {

    /** @param outcome how the loop ended for one candidate */
    fun onOutcome(outcome: AgreementOutcome)

    companion object {
        /** Listens to nothing. */
        @JvmField
        val NONE: AgreementListener = AgreementListener { }
    }
}

/**
 * Asks one or more revisers to [classify] the same pair several times and accepts a relation only when
 * at least [quorum] answers agree; otherwise it gives no classification for that candidate, which every
 * caller reads as undecided: the contradiction-resolution pass retires nothing,
 * [StandingChangeResolver.byClassifier] leaves the change open. Small models answer unevenly, and a
 * relation several answers agree on is worth more than any one of them.
 *
 * The loop is bounded and its order fixed. Vote `i` goes to `voters[i % voters.size]`, so one reviser
 * is asked up to [maxVotes] times, and several are asked in turn. It stops once every candidate has a
 * relation with [quorum] votes, or no relation can reach [quorum] with the votes left. A reviser that
 * throws casts no vote for that turn (an abstention, recorded with its failure); a candidate a reviser
 * gives no answer for abstains the same way. The accepted classification's similarity is the mean of
 * the agreeing votes', and its reasoning lists every vote. [listener] is told every outcome, open ones
 * included.
 *
 * Only [classify] is voted. [revise] and [reviseAll] go to the first voter as they are.
 *
 * @property voters the revisers asked, in turn
 * @property maxVotes the most answers asked for one classification
 * @property quorum how many answers must agree
 * @property listener told how each loop ended
 */
@ApiStatus.Experimental
class AgreeingPropositionReviser @JvmOverloads constructor(
    private val voters: List<PropositionReviser>,
    private val maxVotes: Int = DEFAULT_MAX_VOTES,
    private val quorum: Int = DEFAULT_QUORUM,
    private val listener: AgreementListener = AgreementListener.NONE,
) : PropositionReviser {

    init {
        require(voters.isNotEmpty()) { "an agreement loop needs at least one voter" }
        require(quorum >= 1) { "quorum must be at least 1, was $quorum" }
        require(maxVotes >= quorum) { "maxVotes ($maxVotes) must be at least the quorum ($quorum)" }
    }

    private val logger = LoggerFactory.getLogger(AgreeingPropositionReviser::class.java)

    override fun revise(newProposition: Proposition, repository: PropositionRepository): RevisionResult =
        voters.first().revise(newProposition, repository)

    override fun reviseAll(propositions: List<Proposition>, repository: PropositionRepository): List<RevisionResult> =
        voters.first().reviseAll(propositions, repository)

    override fun classify(newProposition: Proposition, candidates: List<Proposition>): List<ClassifiedProposition> {
        if (candidates.isEmpty()) return emptyList()
        val ids = candidates.map { it.id }.distinct()
        val votes = ids.associateWith { mutableListOf<ClassificationVote>() }
        val agreed = LinkedHashMap<String, PropositionRelation>()
        val hopeless = mutableSetOf<String>()

        for (vote in 0 until maxVotes) {
            val undecided = ids.filter { it !in agreed && it !in hopeless }
            if (undecided.isEmpty()) break
            val voter = vote % voters.size
            val answers = try {
                voters[voter].classify(newProposition, candidates).associateBy { it.proposition.id }
            } catch (e: Exception) {
                logger.warn("Voter {} failed on vote {}: {}", voter, vote, e.message)
                undecided.forEach { votes.getValue(it) += ClassificationVote(vote, voter, null, failure = "${e.javaClass.simpleName}: ${e.message?.take(MAX_FAILURE_CHARS)}") }
                null
            }
            val left = maxVotes - vote - 1
            for (id in undecided) {
                if (answers != null) {
                    val answer = answers[id]
                    votes.getValue(id) += ClassificationVote(vote, voter, answer?.relation, answer?.similarity)
                }
                val counts = votes.getValue(id).mapNotNull { it.relation }.groupingBy { it }.eachCount()
                val top = counts.entries.firstOrNull { it.value >= quorum }
                when {
                    top != null -> agreed[id] = top.key
                    (counts.values.maxOrNull() ?: 0) + left < quorum -> hopeless += id
                }
            }
        }

        return candidates.distinctBy { it.id }.mapNotNull { candidate ->
            val cast = votes.getValue(candidate.id).toList()
            val relation = agreed[candidate.id]
            listener.onOutcome(AgreementOutcome(newProposition, candidate, cast, relation))
            if (relation == null) {
                logger.info("No agreement on {} after {} vote(s); left open", candidate.id.take(8), cast.size)
                return@mapNotNull null
            }
            val agreeing = cast.filter { it.relation == relation }
            ClassifiedProposition(
                proposition = candidate,
                relation = relation,
                similarity = agreeing.mapNotNull { it.similarity }.average().takeUnless { it.isNaN() } ?: 0.0,
                reasoning = "${agreeing.size} of ${cast.size} votes $relation [" +
                    cast.joinToString { "voter ${it.voter}: ${it.relation ?: it.failure ?: "no answer"}" } + "]",
            )
        }
    }

    companion object {
        /** Answers asked for one classification unless told otherwise. */
        const val DEFAULT_MAX_VOTES: Int = 3

        /** Answers that must agree unless told otherwise: two of three. */
        const val DEFAULT_QUORUM: Int = 2

        /** The most characters of a failing voter's message a vote keeps. */
        const val MAX_FAILURE_CHARS: Int = 200
    }
}
