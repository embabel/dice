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
import com.embabel.common.ai.model.EmbeddingService
import com.embabel.common.ai.model.LlmOptions
import com.embabel.dice.projection.memory.CollectorRunner
import com.embabel.dice.projection.memory.CollectorStrategy
import com.embabel.dice.projection.memory.DefaultMemoryConsolidator
import com.embabel.dice.projection.memory.DuplicateCollectorStrategy
import com.embabel.dice.projection.memory.RunAwareCollectorStrategy
import com.embabel.dice.projection.memory.collector.CollectorRunContext
import com.embabel.dice.projection.memory.collector.LexicalSignalScorer
import com.embabel.dice.projection.memory.collector.MultiSignalCollectorStrategy
import com.embabel.dice.projection.memory.collector.VectorCandidatePairSource
import com.embabel.dice.projection.memory.collector.VectorSignalScorer
import com.embabel.dice.proposition.revision.LlmPropositionReviser
import com.embabel.dice.proposition.revision.RevisionResult
import com.embabel.dice.proposition.store.InMemoryPropositionRepository
import com.embabel.dice.spi.InMemoryCollectorTraceStore
import com.embabel.dice.spi.InMemoryConnectedComponentsFinder
import com.embabel.dice.temporal.TemporalMetadata
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.time.Instant

/**
 * One rule for a proposition that says no standing, in the reviser, its batch dedup, both duplicate
 * sweeps and session consolidation: it supports the stated claim with the same words when that claim
 * is the only live standing for them (or the one left holding once a chain collapsed), and stays its
 * own proposition, joining no side, while a chain is open.
 */
class UnsaidStandingTest {

    private val contextId = ContextId("unsaid")
    private val old = Instant.parse("2020-01-01T00:00:00Z")

    /** Every text embeds to the same vector, so the same words are a perfect match. */
    private val embedder = mock<EmbeddingService>().also {
        whenever(it.embed(any<String>())).thenReturn(floatArrayOf(1f, 0f, 0f))
    }
    private val repository = InMemoryPropositionRepository(embedder)

    /** Only exact-text matches are revised here, so the model is never asked. */
    private val reviser = LlmPropositionReviser(llmOptions = LlmOptions(), ai = mockk())

    private fun proposition(
        id: String,
        standing: PropositionStanding?,
        confidence: Double = 0.9,
        status: PropositionStatus = PropositionStatus.ACTIVE,
        text: String = TEXT,
    ) = Proposition(
        id = id,
        contextId = contextId,
        text = text,
        mentions = listOf(EntityMention("Jonas", "Person", resolvedId = "jonas")),
        confidence = confidence,
        grounding = listOf("g-$id"),
        created = old,
        contentRevised = old,
        metadataRevised = old,
        lastAccessed = old,
        status = status,
        standing = standing,
    )

    /** A proposed and an agreed with the same words, both live: the agreed one contradicting the proposed. */
    private fun openChain(): Pair<Proposition, Proposition> {
        val proposed = repository.save(proposition("proposed", PropositionStanding.PROPOSED))
        val agreed = repository.save(
            proposition("agreed", PropositionStanding.AGREED).copy(temporal = TemporalMetadata(contradicts = listOf("proposed"))),
        )
        return proposed to agreed
    }

    // ---- The reviser ----

    @Test
    fun `the reviser folds an unsaid proposition into the one live standing for its words`() {
        val proposed = repository.save(proposition("proposed", PropositionStanding.PROPOSED))

        val result = reviser.revise(proposition("unsaid", null), repository) as RevisionResult.Merged

        assertThat(result.original.id).isEqualTo(proposed.id)
        assertThat(result.revised.standing).isEqualTo(PropositionStanding.PROPOSED)
        assertThat(result.revised.grounding).contains("g-unsaid")
    }

    @Test
    fun `while a chain is open the reviser keeps an unsaid proposition as its own`() {
        openChain()

        val result = reviser.revise(proposition("unsaid", null), repository)

        assertThat(result).isInstanceOf(RevisionResult.New::class.java)
        assertThat((result as RevisionResult.New).proposition.standing).isNull()
    }

    @Test
    fun `while a chain is open an unsaid proposition still reinforces an unsaid one with its words`() {
        openChain()
        val earlier = repository.save(proposition("earlier", null))

        val result = reviser.revise(proposition("unsaid", null), repository) as RevisionResult.Merged

        assertThat(result.original.id).isEqualTo(earlier.id)
    }

    @Test
    fun `once a chain has collapsed the reviser folds an unsaid proposition into the holder`() {
        repository.save(proposition("proposed", PropositionStanding.PROPOSED, status = PropositionStatus.SUPERSEDED))
        val agreed = repository.save(
            proposition("agreed", PropositionStanding.AGREED).copy(temporal = TemporalMetadata(supersedes = listOf("proposed"))),
        )

        val result = reviser.revise(proposition("unsaid", null), repository) as RevisionResult.Merged

        assertThat(result.original.id).isEqualTo(agreed.id)
    }

    @Test
    fun `in a batch an unsaid repeat folds into the one standing said, and stays its own beside an open chain`() {
        val single = reviser.reviseAll(listOf(proposition("p", PropositionStanding.PROPOSED), proposition("u", null)), repository)
        assertThat(single).hasSize(2)
        assertThat(single[0]).isInstanceOf(RevisionResult.New::class.java)
        val folded = single[1] as RevisionResult.Merged
        assertThat(folded.original.id).isEqualTo("p")
        assertThat(folded.revised.standing).isEqualTo(PropositionStanding.PROPOSED)
        assertThat(folded.revised.grounding).containsExactlyInAnyOrder("g-p", "g-u")

        val open = reviser.reviseAll(
            listOf(
                proposition("p2", PropositionStanding.PROPOSED, text = OTHER),
                proposition("a2", PropositionStanding.AGREED, text = OTHER),
                proposition("u2", null, text = OTHER),
            ),
            InMemoryPropositionRepository(embedder),
        )
        assertThat(open).hasSize(3)
        assertThat(open[1]).isInstanceOf(RevisionResult.Contradicted::class.java)
        val own = open[2] as RevisionResult.New
        assertThat(own.proposition.id).isEqualTo("u2")
        assertThat(own.proposition.standing).isNull()
    }

    @Test
    fun `in a batch an unsaid proposition beside a stored open chain stays its own`() {
        openChain()

        val results = reviser.reviseAll(listOf(proposition("unsaid", null)), repository)

        assertThat(results.single()).isInstanceOf(RevisionResult.New::class.java)
    }

    // ---- The duplicate sweep ----

    enum class Strategy { DUPLICATE, MULTI_SIGNAL }

    private fun strategy(kind: Strategy, trace: InMemoryCollectorTraceStore = InMemoryCollectorTraceStore()): RunAwareCollectorStrategy = when (kind) {
        Strategy.DUPLICATE -> DuplicateCollectorStrategy(traceStore = trace)
        Strategy.MULTI_SIGNAL -> MultiSignalCollectorStrategy(
            pairSources = listOf(VectorCandidatePairSource(repository)),
            scorers = listOf(VectorSignalScorer(), LexicalSignalScorer()),
            componentsFinder = InMemoryConnectedComponentsFinder(),
            traceStore = trace,
        )
    }

    private fun sweep(kind: Strategy) {
        val strategy: CollectorStrategy = strategy(kind)
        CollectorRunner.withRepository(repository).withStrategy(strategy).build().run(contextId, dryRun = false)
    }

    private fun stored(id: String): Proposition = repository.findById(id)!!

    @ParameterizedTest
    @EnumSource(Strategy::class)
    fun `the sweep folds an unsaid proposition into the one live standing, which survives`(kind: Strategy) {
        repository.save(proposition("proposed", PropositionStanding.PROPOSED, confidence = 0.6))
        repository.save(proposition("unsaid", null, confidence = 0.95))

        sweep(kind)

        assertThat(stored("proposed").status).isEqualTo(PropositionStatus.ACTIVE)
        assertThat(stored("proposed").standing).isEqualTo(PropositionStanding.PROPOSED)
        assertThat(stored("proposed").grounding).containsExactlyInAnyOrder("g-proposed", "g-unsaid")
        assertThat(stored("unsaid").status).isEqualTo(PropositionStatus.STALE)
    }

    @ParameterizedTest
    @EnumSource(Strategy::class)
    fun `while a chain is open the sweep keeps an unsaid proposition apart from both sides`(kind: Strategy) {
        openChain()
        repository.save(proposition("unsaid", null))

        sweep(kind)

        assertThat(listOf("proposed", "agreed", "unsaid").map { stored(it).status }).containsOnly(PropositionStatus.ACTIVE)
        assertThat(stored("unsaid").grounding).containsExactly("g-unsaid")
    }

    @ParameterizedTest
    @EnumSource(Strategy::class)
    fun `once a chain has collapsed the sweep folds an unsaid proposition into the holder`(kind: Strategy) {
        repository.save(proposition("proposed", PropositionStanding.PROPOSED, status = PropositionStatus.SUPERSEDED))
        repository.save(proposition("agreed", PropositionStanding.AGREED, confidence = 0.6))
        repository.save(proposition("unsaid", null, confidence = 0.95))

        sweep(kind)

        assertThat(stored("agreed").status).isEqualTo(PropositionStatus.ACTIVE)
        assertThat(stored("agreed").grounding).containsExactlyInAnyOrder("g-agreed", "g-unsaid")
        assertThat(stored("unsaid").status).isEqualTo(PropositionStatus.STALE)
        assertThat(stored("proposed").status).isEqualTo(PropositionStatus.SUPERSEDED)
    }

    @ParameterizedTest
    @EnumSource(Strategy::class)
    fun `a sweep over a snapshot without the chain's other side still keeps an unsaid proposition apart`(kind: Strategy) {
        val (proposed, _) = openChain()
        val unsaid = repository.save(proposition("unsaid", null))

        val marks = strategy(kind, InMemoryCollectorTraceStore())
            .mark(listOf(proposed, unsaid), repository, CollectorRunContext(runId = "snapshot", contextId = contextId))

        assertThat(marks).isEmpty()
    }

    @Test
    fun `the duplicate sweep's trace vetoes an unsaid proposition's edges to two standings it cannot both join`() {
        repository.save(proposition("proposed", PropositionStanding.PROPOSED, text = "Jonas Weber schlägt Malerbetrieb Nord vor"))
        repository.save(proposition("agreed", PropositionStanding.AGREED, text = "Jonas Weber nimmt Malerbetrieb Nord"))
        val candidates = listOf(
            repository.findById("proposed")!!,
            repository.findById("agreed")!!,
            repository.save(proposition("unsaid", null)),
        )
        val trace = InMemoryCollectorTraceStore()

        val marks = strategy(Strategy.DUPLICATE, trace)
            .mark(candidates, repository, CollectorRunContext(runId = "trace", contextId = contextId))

        assertThat(marks).isEmpty()
        val unsaidEdges = trace.edgesFor("trace").filter { "unsaid" in listOf(it.anchorId, it.memberId) }
        assertThat(unsaidEdges).hasSize(2).allMatch { it.vetoed }
    }

    /** A standing change left open in other words (a classifier called them IDENTICAL): proposed, and agreed in other words, linked. */
    private fun openChainInOtherWords(): Pair<Proposition, Proposition> =
        proposition("proposed", PropositionStanding.PROPOSED) to
            proposition("agreed", PropositionStanding.AGREED, text = "Jonas Weber nimmt Malerbetrieb Nord.")
                .copy(temporal = TemporalMetadata(contradicts = listOf("proposed")))

    @Test
    fun `while a chain in other words is open the reviser keeps an unsaid proposition as its own`() {
        val (proposed, agreed) = openChainInOtherWords()
        repository.save(proposed)
        repository.save(agreed)

        val result = reviser.revise(proposition("unsaid", null), repository)

        assertThat(result).isInstanceOf(RevisionResult.New::class.java)
    }

    @Test
    fun `while a chain in other words is open consolidation keeps an unsaid session proposition as its own`() {
        val (proposed, agreed) = openChainInOtherWords()

        val result = DefaultMemoryConsolidator().consolidate(listOf(proposition("session", null)), listOf(proposed, agreed))

        assertThat(result.reinforced).isEmpty()
        assertThat(result.merged).isEmpty()
        assertThat(result.promoted.map { it.id }).containsExactly("session")
    }

    // ---- Words in other scripts ----

    @Test
    fun `two unrelated Japanese propositions with different standings are no open chain`() {
        val proposed = proposition("proposed", PropositionStanding.PROPOSED, text = "田中さんは東京支店を提案した")
        val agreed = proposition("agreed", PropositionStanding.AGREED, text = "佐藤さんは大阪の会議に同意した")

        val live = LiveStandings.of(listOf(proposed, agreed))

        assertThat(live.isOpen(proposed)).isFalse()
        assertThat(live.isOpen(agreed)).isFalse()
        assertThat(live.standingsFor(proposed)).isEqualTo(1)
    }

    @Test
    fun `the reviser folds an unsaid Japanese proposition into its one standing beside unrelated Japanese ones`() {
        val proposed = repository.save(proposition("proposed", PropositionStanding.PROPOSED, text = "田中さんは東京支店を提案した"))
        repository.save(proposition("agreed", PropositionStanding.AGREED, text = "佐藤さんは大阪の会議に同意した"))

        val result = reviser.revise(proposition("unsaid", null, text = "田中さんは東京支店を提案した。"), repository) as RevisionResult.Merged

        assertThat(result.original.id).isEqualTo(proposed.id)
    }

    // ---- Session consolidation ----

    @Test
    fun `consolidation reinforces the one live standing with an unsaid session proposition`() {
        val stated = proposition("stated", PropositionStanding.AGREED)

        val result = DefaultMemoryConsolidator().consolidate(listOf(proposition("session", null)), listOf(stated))

        assertThat(result.reinforced.map { it.id }).containsExactly("stated")
        assertThat(result.reinforced.single().standing).isEqualTo(PropositionStanding.AGREED)
        assertThat(result.promoted).isEmpty()
    }

    @Test
    fun `while a chain is open consolidation keeps an unsaid session proposition as its own`() {
        val proposed = proposition("proposed", PropositionStanding.PROPOSED)
        val agreed = proposition("agreed", PropositionStanding.AGREED).copy(temporal = TemporalMetadata(contradicts = listOf("proposed")))

        val result = DefaultMemoryConsolidator().consolidate(listOf(proposition("session", null)), listOf(proposed, agreed))

        assertThat(result.reinforced).isEmpty()
        assertThat(result.merged).isEmpty()
        assertThat(result.promoted.map { it.id }).containsExactly("session")
    }

    @Test
    fun `once a chain has collapsed consolidation reinforces the holder`() {
        val proposed = proposition("proposed", PropositionStanding.PROPOSED, status = PropositionStatus.SUPERSEDED)
        val agreed = proposition("agreed", PropositionStanding.AGREED)

        val result = DefaultMemoryConsolidator().consolidate(listOf(proposition("session", null)), listOf(proposed, agreed))

        assertThat(result.reinforced.map { it.id }).containsExactly("agreed")
    }

    @Test
    fun `a merge of an unsaid session proposition into a stated one keeps the standing`() {
        val stated = proposition("stated", PropositionStanding.AGREED, confidence = 0.5, text = "Jonas Weber agrees to Malerbetrieb Nord for the stairs")
        val session = proposition("session", null, confidence = 0.95, text = "Jonas Weber agrees to Malerbetrieb Nord")

        val result = DefaultMemoryConsolidator().consolidate(listOf(session), listOf(stated))

        assertThat(result.merged.single().result.standing).isEqualTo(PropositionStanding.AGREED)
        assertThat(result.merged.single().result.text).isEqualTo(session.text)
    }

    private companion object {
        const val TEXT = "Jonas Weber schlägt Malerbetrieb Nord vor."
        const val OTHER = "Lea Brandt nimmt den Dienstag."
    }
}
