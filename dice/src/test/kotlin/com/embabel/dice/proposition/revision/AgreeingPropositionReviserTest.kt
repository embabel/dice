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

import com.embabel.agent.core.ContextId
import com.embabel.dice.common.DiceMetadataKeys
import com.embabel.dice.operations.consolidation.ConsolidationPassResult
import com.embabel.dice.operations.consolidation.ContradictionResolutionPass
import com.embabel.dice.proposition.EntityMention
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.PropositionRepository
import com.embabel.dice.proposition.PropositionStatus
import com.embabel.dice.proposition.store.InMemoryPropositionRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import com.embabel.dice.proposition.revision.PropositionRelation.CONTRADICTORY
import com.embabel.dice.proposition.revision.PropositionRelation.IDENTICAL
import com.embabel.dice.proposition.revision.PropositionRelation.SIMILAR
import com.embabel.dice.proposition.revision.PropositionRelation.UNRELATED

/** The agreement loop over fake classifiers: no model is called. */
class AgreeingPropositionReviserTest {

    private fun proposition(id: String, text: String = "prop-$id", confidence: Double = 0.8) = Proposition(
        id = id,
        contextId = ContextId("ctx"),
        text = text,
        mentions = listOf(EntityMention(span = "Jonas", type = "Person", resolvedId = "jonas")),
        confidence = confidence,
    )

    private val incoming = proposition("new")
    private val stored = proposition("old")

    /**
     * A classifier that answers from a script, one answer per call, and counts its calls. A null
     * answer throws; a relation answers it for every candidate.
     */
    private class Scripted(vararg answers: PropositionRelation?) : PropositionReviser {
        private val script = answers.toList()
        var calls = 0
            private set

        override fun revise(newProposition: Proposition, repository: PropositionRepository): RevisionResult =
            RevisionResult.New(newProposition)

        override fun classify(newProposition: Proposition, candidates: List<Proposition>): List<ClassifiedProposition> {
            val answer = script[calls++ % script.size] ?: throw IllegalStateException("model down")
            return candidates.map { ClassifiedProposition(it, answer, 0.6 + calls / 10.0, "scripted") }
        }
    }

    private fun outcomes() = mutableListOf<AgreementOutcome>()

    @Test
    fun `agreeing answers are accepted as soon as the quorum is reached`() {
        val model = Scripted(CONTRADICTORY)
        val seen = outcomes()
        val result = AgreeingPropositionReviser(listOf(model), listener = seen::add).classify(incoming, listOf(stored))

        assertThat(model.calls).isEqualTo(2)
        val accepted = result.single()
        assertThat(accepted.relation).isEqualTo(CONTRADICTORY)
        assertThat(accepted.similarity).isEqualTo((0.7 + 0.8) / 2, org.assertj.core.data.Offset.offset(1e-9))
        assertThat(accepted.reasoning).isEqualTo("2 of 2 votes CONTRADICTORY [voter 0: CONTRADICTORY, voter 0: CONTRADICTORY]")
        assertThat(seen.single().agreed).isEqualTo(CONTRADICTORY)
        assertThat(seen.single().votes.map { it.vote }).containsExactly(0, 1)
    }

    @Test
    fun `a split vote leaves the candidate open, every vote recorded`() {
        val seen = outcomes()
        val result = AgreeingPropositionReviser(
            listOf(Scripted(CONTRADICTORY), Scripted(SIMILAR), Scripted(IDENTICAL)),
            listener = seen::add,
        ).classify(incoming, listOf(stored))

        assertThat(result).isEmpty()
        val outcome = seen.single()
        assertThat(outcome.isOpen).isTrue()
        assertThat(outcome.votes.map { it.voter to it.relation })
            .containsExactly(0 to CONTRADICTORY, 1 to SIMILAR, 2 to IDENTICAL)
    }

    @Test
    fun `a model that flip-flops never reaches the quorum`() {
        val model = Scripted(CONTRADICTORY, SIMILAR)
        val seen = outcomes()
        val result = AgreeingPropositionReviser(listOf(model), maxVotes = 4, quorum = 3, listener = seen::add)
            .classify(incoming, listOf(stored))

        assertThat(result).isEmpty()
        // Two to two after the fourth vote: the bound is reached and the conflict stays open.
        assertThat(model.calls).isEqualTo(4)
        assertThat(seen.single().votes.map { it.relation }).containsExactly(CONTRADICTORY, SIMILAR, CONTRADICTORY, SIMILAR)
    }

    @Test
    fun `a failing voter abstains with its failure recorded, and the others can still agree`() {
        val seen = outcomes()
        val result = AgreeingPropositionReviser(
            listOf(Scripted(null), Scripted(SIMILAR)),
            maxVotes = 4,
            listener = seen::add,
        ).classify(incoming, listOf(stored))

        assertThat(result.single().relation).isEqualTo(SIMILAR)
        val votes = seen.single().votes
        assertThat(votes.map { it.voter }).containsExactly(0, 1, 0, 1)
        assertThat(votes[0].relation).isNull()
        assertThat(votes[0].failure).isEqualTo("IllegalStateException: model down")
        assertThat(result.single().reasoning).contains("voter 0: IllegalStateException: model down")
    }

    @Test
    fun `a failing voter's long message is cut, so the reasoning kept stays short`() {
        val verbose = object : PropositionReviser {
            override fun revise(newProposition: Proposition, repository: PropositionRepository) = RevisionResult.New(newProposition)
            override fun classify(newProposition: Proposition, candidates: List<Proposition>): List<ClassifiedProposition> =
                throw IllegalStateException("x".repeat(10_000))
        }
        val result = AgreeingPropositionReviser(listOf(verbose, Scripted(SIMILAR)), maxVotes = 4).classify(incoming, listOf(stored))

        assertThat(result.single().reasoning!!.length).isLessThan(4 * AgreeingPropositionReviser.MAX_FAILURE_CHARS)
    }

    @Test
    fun `when every voter fails the candidate stays open and nothing is thrown`() {
        val seen = outcomes()
        val result = AgreeingPropositionReviser(listOf(Scripted(null)), listener = seen::add)
            .classify(incoming, listOf(stored))

        assertThat(result).isEmpty()
        assertThat(seen.single().votes).hasSize(2) // the third vote could no longer reach two
        assertThat(seen.single().votes.all { it.failure != null }).isTrue()
    }

    @Test
    fun `a candidate a voter gives no answer for abstains`() {
        val silent = object : PropositionReviser {
            override fun revise(newProposition: Proposition, repository: PropositionRepository) = RevisionResult.New(newProposition)
            override fun classify(newProposition: Proposition, candidates: List<Proposition>) = emptyList<ClassifiedProposition>()
        }
        val seen = outcomes()
        assertThat(AgreeingPropositionReviser(listOf(silent), listener = seen::add).classify(incoming, listOf(stored))).isEmpty()
        assertThat(seen.single().votes.map { it.relation }).containsOnlyNulls()
    }

    @Test
    fun `each candidate is decided on its own`() {
        val other = proposition("other")
        val byCandidate = object : PropositionReviser {
            var calls = 0
            override fun revise(newProposition: Proposition, repository: PropositionRepository) = RevisionResult.New(newProposition)
            override fun classify(newProposition: Proposition, candidates: List<Proposition>): List<ClassifiedProposition> {
                calls++
                return listOf(
                    ClassifiedProposition(stored, CONTRADICTORY, 0.9),
                    ClassifiedProposition(other, listOf(UNRELATED, SIMILAR, IDENTICAL)[(calls - 1) % 3], 0.5),
                )
            }
        }
        val result = AgreeingPropositionReviser(listOf(byCandidate)).classify(incoming, listOf(stored, other))

        assertThat(result.map { it.proposition.id to it.relation }).containsExactly("old" to CONTRADICTORY)
        assertThat(byCandidate.calls).isEqualTo(3)
    }

    @Test
    fun `the loop's bounds are checked, and revise goes to the first voter`() {
        assertThatThrownBy { AgreeingPropositionReviser(emptyList()) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { AgreeingPropositionReviser(listOf(Scripted(SIMILAR)), maxVotes = 1, quorum = 2) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { AgreeingPropositionReviser(listOf(Scripted(SIMILAR)), quorum = 0) }
            .isInstanceOf(IllegalArgumentException::class.java)
        val first = Scripted(SIMILAR)
        val reviser = AgreeingPropositionReviser(listOf(first, Scripted(SIMILAR)))
        assertThat(reviser.revise(incoming, InMemoryPropositionRepository())).isEqualTo(RevisionResult.New(incoming))
        assertThat(reviser.classify(incoming, emptyList())).isEmpty()
        assertThat(first.calls).isZero()
    }

    @Test
    fun `the contradiction-resolution pass retires only what the votes agree on, and records it`() {
        val strong = proposition("a", confidence = 0.9)
        val weak = proposition("b", confidence = 0.3)

        val agreed = ContradictionResolutionPass(AgreeingPropositionReviser(listOf(Scripted(CONTRADICTORY))))
            .run(ContextId("ctx"), listOf(strong, weak))
        val retired = (agreed as ConsolidationPassResult.Changed).propositionsToSave.single()
        assertThat(retired.id).isEqualTo("b")
        assertThat(retired.status).isEqualTo(PropositionStatus.CONTRADICTED)
        assertThat(retired.metadata[DiceMetadataKeys.RESOLVED_BY] as String)
            .startsWith("contradiction-resolution: weaker than a (2 of 2 votes CONTRADICTORY")

        val split = ContradictionResolutionPass(
            AgreeingPropositionReviser(listOf(Scripted(CONTRADICTORY), Scripted(SIMILAR), Scripted(UNRELATED))),
        ).run(ContextId("ctx"), listOf(strong, weak))
        assertThat(split).isInstanceOf(ConsolidationPassResult.NoOp::class.java)
    }
}
