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
import com.embabel.dice.projection.prolog.PrologEngine
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.PropositionRepository
import com.embabel.dice.proposition.PropositionStanding
import com.embabel.dice.proposition.PropositionStanding.Companion.AGREED
import com.embabel.dice.proposition.PropositionStanding.Companion.DECLINED
import com.embabel.dice.proposition.PropositionStanding.Companion.PROPOSED
import com.embabel.dice.proposition.StandingStage
import com.embabel.dice.proposition.revision.StandingResolution.Holds
import com.embabel.dice.spi.AlwaysContradictionDetector
import com.embabel.dice.spi.AuthorityResolver
import com.embabel.dice.spi.AuthorityTier
import com.embabel.dice.spi.ConflictType
import com.embabel.dice.spi.TemporalConflictDetector
import com.embabel.dice.temporal.TemporalMetadata
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Instant

/** The well-known standing-change resolvers, each without a model. */
class StandingChangeResolverTest {

    private val t0 = Instant.parse("2026-12-01T09:00:00Z")
    private val t1 = Instant.parse("2026-12-02T09:00:00Z")

    private fun said(id: String, standing: PropositionStanding?, at: Instant, metadata: Map<String, Any> = emptyMap()) = Proposition(
        id = id,
        contextId = ContextId("ctx"),
        text = "Jonas Weber chooses Malerbetrieb Nord",
        mentions = emptyList(),
        confidence = 0.8,
        created = at,
        contentRevised = at,
        metadataRevised = at,
        lastAccessed = at,
        standing = standing,
        metadata = metadata,
    )

    private val proposed = said("old", PROPOSED, t0)
    private val agreed = said("new", AGREED, t1)

    private fun classifier(relation: PropositionRelation?, fail: Boolean = false) = object : PropositionReviser {
        override fun revise(newProposition: Proposition, repository: PropositionRepository) = RevisionResult.New(newProposition)
        override fun classify(newProposition: Proposition, candidates: List<Proposition>): List<ClassifiedProposition> {
            if (fail) throw IllegalStateException("down")
            return relation?.let { r -> candidates.map { ClassifiedProposition(it, r, 0.8, "why") } } ?: emptyList()
        }
    }

    @Test
    fun `DEFAULT leaves every change open`() {
        val r = StandingChangeResolver.DEFAULT.resolve(proposed, agreed)
        assertThat(r).isEqualTo(StandingResolution(Holds.OPEN, ConflictType.Contradiction, "open"))
    }

    @Test
    fun `NEWEST lets the newer statement hold, by observed time first`() {
        assertThat(StandingChangeResolver.NEWEST.resolve(proposed, agreed))
            .isEqualTo(StandingResolution.incomingHolds("newest: incoming is not older than stored"))
        // Mail read late: the incoming statement was observed before the stored one.
        val late = agreed.withTemporal(TemporalMetadata(observedAt = t0.minusSeconds(60)))
        val r = StandingChangeResolver.NEWEST.resolve(proposed, late)
        assertThat(r.holds).isEqualTo(Holds.STORED)
        assertThat(r.conflictType).isEqualTo(ConflictType.WorldProgression)
        // A tie lets the incoming one hold.
        assertThat(StandingChangeResolver.NEWEST.resolve(proposed, said("tie", AGREED, t0)).holds).isEqualTo(Holds.INCOMING)
    }

    @Test
    fun `a conflict detector adapts, its type recorded`() {
        val open = StandingChangeResolver.of("always", AlwaysContradictionDetector).resolve(proposed, agreed)
        assertThat(open).isEqualTo(StandingResolution.open("always: Contradiction"))
        val evolving = mapOf(Proposition.PREDICATE to "role")
        val temporal = StandingChangeResolver.of("temporal", TemporalConflictDetector())
            .resolve(said("old", PROPOSED, t0, evolving), said("new", AGREED, t1, evolving))
        assertThat(temporal).isEqualTo(StandingResolution.incomingHolds("temporal: WorldProgression"))
    }

    @Test
    fun `the classifier resolver leaves a contradiction open and lets the newer hold when the matter moved on`() {
        assertThat(StandingChangeResolver.byClassifier(classifier(PropositionRelation.CONTRADICTORY)).resolve(proposed, agreed))
            .isEqualTo(StandingResolution.open("classifier: CONTRADICTORY (why)"))
        assertThat(StandingChangeResolver.byClassifier(classifier(PropositionRelation.SIMILAR)).resolve(proposed, agreed))
            .isEqualTo(StandingResolution.incomingHolds("classifier: SIMILAR (why); newest: incoming is not older than stored"))
        assertThat(StandingChangeResolver.byClassifier(classifier(PropositionRelation.UNRELATED)).resolve(proposed, agreed).holds)
            .isEqualTo(Holds.OPEN)
        assertThat(StandingChangeResolver.byClassifier(classifier(null)).resolve(proposed, agreed))
            .isEqualTo(StandingResolution.open("classifier: no answer"))
        assertThat(StandingChangeResolver.byClassifier(classifier(null, fail = true)).resolve(proposed, agreed))
            .isEqualTo(StandingResolution.open("classifier: failed (IllegalStateException)"))
    }

    @Test
    fun `the classifier resolver over an agreement loop holds only on agreement`() {
        val split = AgreeingPropositionReviser(listOf(classifier(PropositionRelation.SIMILAR), classifier(PropositionRelation.CONTRADICTORY)), maxVotes = 2)
        assertThat(StandingChangeResolver.byClassifier(split).resolve(proposed, agreed)).isEqualTo(StandingResolution.open("classifier: no answer"))
        val agreeing = AgreeingPropositionReviser(listOf(classifier(PropositionRelation.SIMILAR)))
        val r = StandingChangeResolver.byClassifier(agreeing).resolve(proposed, agreed)
        assertThat(r.holds).isEqualTo(Holds.INCOMING)
        assertThat(r.resolvedBy).startsWith("classifier: SIMILAR (2 of 2 votes SIMILAR")
    }

    @Test
    fun `Prolog rules decide either way, or leave it open`() {
        val rules = PrologEngine.fromTheory(
            """
            supersedes_standing(agreed, proposed).
            supersedes_standing(declined, proposed).
            """.trimIndent(),
        )
        val resolver = StandingChangeResolver.byRules(rules)
        assertThat(resolver.resolve(proposed, agreed))
            .isEqualTo(StandingResolution.incomingHolds("rules: supersedes_standing(agreed, proposed)"))
        assertThat(resolver.resolve(agreed, said("p", PROPOSED, t1)))
            .isEqualTo(StandingResolution.storedHolds("rules: supersedes_standing(agreed, proposed)"))
        assertThat(resolver.resolve(agreed, said("d", DECLINED, t1)).holds).isEqualTo(Holds.OPEN)
        assertThat(resolver.resolve(said("u", null, t0), agreed).resolvedBy)
            .isEqualTo("rules: neither supersedes_standing(agreed, unsaid) nor supersedes_standing(unsaid, agreed)")
        assertThatThrownBy { StandingChangeResolver.byRules(rules, "Bad Goal") }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `rules name an application's words as atoms, quoted where a word is no plain atom`() {
        val suspected = said("s", PropositionStanding("suspected", StandingStage.OPEN), t0)
        val ruledOut = said("r", PropositionStanding("ruled out", StandingStage.REJECTED), t1)
        val geprueft = said("g", PropositionStanding("Überprüft", StandingStage.SETTLED), t1)
        val rules = PrologEngine.fromTheory(
            """
            supersedes_standing(ruled_out, suspected).
            supersedes_standing('überprüft', suspected).
            """.trimIndent(),
        )
        val resolver = StandingChangeResolver.byRules(rules)
        assertThat(resolver.resolve(suspected, ruledOut))
            .isEqualTo(StandingResolution.incomingHolds("rules: supersedes_standing(ruled_out, suspected)"))
        assertThat(resolver.resolve(suspected, geprueft))
            .isEqualTo(StandingResolution.incomingHolds("rules: supersedes_standing('überprüft', suspected)"))
    }

    @Test
    fun `a lower authority cannot override a higher one`() {
        val manager = said("old", PROPOSED, t0, mapOf("role" to "manager"))
        val report = said("new", AGREED, t1, mapOf("role" to "report"))
        val tiers = object : AuthorityResolver {
            override fun resolve(proposition: Proposition) =
                if (proposition.metadata["role"] == "manager") AuthorityTier.PRIMARY else AuthorityTier.SECONDARY
        }
        val guarded = StandingChangeResolver.NEWEST.unlessOutranked(tiers)
        assertThat(guarded.resolve(manager, report)).isEqualTo(
            StandingResolution.open("newest: incoming is not older than stored; outranked: SECONDARY cannot override PRIMARY"),
        )
        // The manager overriding the report holds.
        assertThat(guarded.resolve(report, said("m2", DECLINED, t1.plusSeconds(1), mapOf("role" to "manager"))).holds)
            .isEqualTo(Holds.INCOMING)
        // An open change stays open.
        assertThat(StandingChangeResolver.DEFAULT.unlessOutranked(tiers).resolve(manager, report))
            .isEqualTo(StandingResolution.open("open"))
    }

    @Test
    fun `a resolution's kind must match which side holds`() {
        assertThatThrownBy { StandingResolution(Holds.OPEN, ConflictType.WorldProgression, "x") }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { StandingResolution(Holds.INCOMING, ConflictType.Contradiction, "x") }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { StandingResolution.open(" ") }.isInstanceOf(IllegalArgumentException::class.java)
        assertThat(StandingResolution.open("custom", ConflictType.Custom("debate")).holds).isEqualTo(Holds.OPEN)
        assertThat(StandingResolution.incomingHolds("fix", ConflictType.Revision).holds).isEqualTo(Holds.INCOMING)
    }
}
