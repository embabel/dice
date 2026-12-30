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

import com.embabel.agent.core.ContextId
import com.embabel.common.ai.model.EmbeddingService
import com.embabel.common.ai.model.LlmOptions
import com.embabel.dice.projection.memory.collector.CollectorRunContext
import com.embabel.dice.projection.memory.collector.LexicalSignalScorer
import com.embabel.dice.projection.memory.collector.MultiSignalCollectorStrategy
import com.embabel.dice.projection.memory.collector.VectorCandidatePairSource
import com.embabel.dice.projection.memory.collector.VectorSignalScorer
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.PropositionStanding
import com.embabel.dice.proposition.PropositionStatus
import com.embabel.dice.proposition.revision.LlmPropositionReviser
import com.embabel.dice.proposition.revision.RevisionResult
import com.embabel.dice.proposition.revision.StandingChangeResolver
import com.embabel.dice.proposition.store.InMemoryPropositionRepository
import com.embabel.dice.spi.InMemoryCollectorTraceStore
import com.embabel.dice.spi.InMemoryConnectedComponentsFinder
import io.mockk.mockk
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.time.Instant

/**
 * The duplicate sweep treats propositions with different standings as different claims: the same
 * words proposed and agreed are never folded together while both are ACTIVE. Only once a standing
 * chain has collapsed them, one superseding the other, is there a single claim left for the sweep.
 * Each case runs through the whole collector (strategy, merging sweep policy, store writes) with
 * both duplicate strategies.
 */
class StandingDuplicateSweepTest {

    private val contextId = ContextId("standing-sweep")
    private val old = Instant.parse("2020-01-01T00:00:00Z")

    /** Every text embeds to the same vector, so the same words are a perfect match. */
    private val embedder = mock<EmbeddingService>().also {
        whenever(it.embed(any<String>())).thenReturn(floatArrayOf(1f, 0f, 0f))
    }
    private val repository = InMemoryPropositionRepository(embedder)

    /** Only exact-text matches are revised here, so the model is never asked. */
    private val reviser = LlmPropositionReviser(llmOptions = LlmOptions(), ai = mockk())

    enum class Strategy {
        DUPLICATE,
        MULTI_SIGNAL,
    }

    private fun strategy(kind: Strategy): CollectorStrategy = when (kind) {
        Strategy.DUPLICATE -> DuplicateCollectorStrategy(traceStore = InMemoryCollectorTraceStore())
        Strategy.MULTI_SIGNAL -> MultiSignalCollectorStrategy(
            pairSources = listOf(VectorCandidatePairSource(repository)),
            scorers = listOf(VectorSignalScorer(), LexicalSignalScorer()),
            componentsFinder = InMemoryConnectedComponentsFinder(),
            traceStore = InMemoryCollectorTraceStore(),
        )
    }

    private fun sweep(kind: Strategy) {
        CollectorRunner.withRepository(repository).withStrategy(strategy(kind)).build().run(contextId, dryRun = false)
    }

    private fun proposition(standing: PropositionStanding?, grounding: String, confidence: Double = 0.9) = Proposition(
        contextId = contextId,
        text = TEXT,
        mentions = emptyList(),
        confidence = confidence,
        grounding = listOf(grounding),
        created = old,
        contentRevised = old,
        metadataRevised = old,
        lastAccessed = old,
        standing = standing,
    )

    /** Stores [first], then revises [second] against it the way a pipeline does, saving both sides. */
    private fun told(
        first: PropositionStanding?,
        second: PropositionStanding?,
        resolver: StandingChangeResolver = StandingChangeResolver.DEFAULT,
    ): RevisionResult.Contradicted {
        repository.save(proposition(first, "c1"))
        val result = reviser.withStandingResolver(resolver)
            .revise(proposition(second, "c2"), repository) as RevisionResult.Contradicted
        repository.save(result.original)
        repository.save(result.new)
        return result
    }

    private fun stored(p: Proposition): Proposition = repository.findById(p.id)!!

    @ParameterizedTest
    @EnumSource(Strategy::class)
    fun `the same words proposed and agreed, left open, are two claims the sweep keeps apart`(kind: Strategy) {
        val change = told(PropositionStanding.PROPOSED, PropositionStanding.AGREED)
        assertThat(change.original.status).isEqualTo(PropositionStatus.ACTIVE)
        assertThat(change.new.status).isEqualTo(PropositionStatus.ACTIVE)

        sweep(kind)

        val proposed = stored(change.original)
        val agreed = stored(change.new)
        assertThat(proposed.status).isEqualTo(PropositionStatus.ACTIVE)
        assertThat(agreed.status).isEqualTo(PropositionStatus.ACTIVE)
        assertThat(proposed.standing).isEqualTo(PropositionStanding.PROPOSED)
        assertThat(agreed.standing).isEqualTo(PropositionStanding.AGREED)
        assertThat(proposed.grounding).containsExactly("c1")
        assertThat(agreed.grounding).containsExactly("c2")
        assertThat(agreed.temporal?.contradicts).containsExactly(proposed.id)
    }

    @ParameterizedTest
    @EnumSource(Strategy::class)
    fun `the same words said without a standing fold into the one standing said, which survives`(kind: Strategy) {
        val change = told(null, PropositionStanding.PROPOSED)

        sweep(kind)

        assertThat(stored(change.original).status).isEqualTo(PropositionStatus.STALE)
        assertThat(stored(change.new).status).isEqualTo(PropositionStatus.ACTIVE)
        assertThat(stored(change.new).standing).isEqualTo(PropositionStanding.PROPOSED)
        assertThat(stored(change.new).grounding).containsExactlyInAnyOrder("c1", "c2")
    }

    @ParameterizedTest
    @EnumSource(Strategy::class)
    fun `the same words in the same standing still fold`(kind: Strategy) {
        val strong = repository.save(proposition(PropositionStanding.AGREED, "c1", confidence = 0.9))
        val weak = repository.save(proposition(PropositionStanding.AGREED, "c2", confidence = 0.5))

        sweep(kind)

        assertThat(stored(strong).status).isEqualTo(PropositionStatus.ACTIVE)
        assertThat(stored(strong).grounding).containsExactlyInAnyOrder("c1", "c2")
        assertThat(stored(weak).status).isEqualTo(PropositionStatus.STALE)
    }

    @ParameterizedTest
    @EnumSource(Strategy::class)
    fun `the same words with no standing on either side still fold`(kind: Strategy) {
        val strong = repository.save(proposition(null, "c1", confidence = 0.9))
        val weak = repository.save(proposition(null, "c2", confidence = 0.5))

        sweep(kind)

        assertThat(stored(strong).status).isEqualTo(PropositionStatus.ACTIVE)
        assertThat(stored(weak).status).isEqualTo(PropositionStatus.STALE)
    }

    @ParameterizedTest
    @EnumSource(Strategy::class)
    fun `once a chain has collapsed them, the holder folds with its own standing and the superseded one is left as it is`(
        kind: Strategy,
    ) {
        val change = told(PropositionStanding.PROPOSED, PropositionStanding.AGREED, StandingChangeResolver.NEWEST)
        val superseded = stored(change.original)
        assertThat(superseded.status).isEqualTo(PropositionStatus.SUPERSEDED)
        val repeat = repository.save(proposition(PropositionStanding.AGREED, "c3", confidence = 0.5))

        sweep(kind)

        assertThat(stored(change.original)).isEqualTo(superseded)
        val holder = stored(change.new)
        assertThat(holder.status).isEqualTo(PropositionStatus.ACTIVE)
        assertThat(holder.standing).isEqualTo(PropositionStanding.AGREED)
        assertThat(holder.temporal?.supersedes).containsExactly(superseded.id)
        assertThat(holder.grounding).containsExactlyInAnyOrder("c2", "c3")
        assertThat(holder.grounding).doesNotContain("c1")
        assertThat(stored(repeat).status).isEqualTo(PropositionStatus.STALE)
    }

    @ParameterizedTest
    @EnumSource(Strategy::class)
    fun `a cluster that mixes standings folds each standing on its own`(kind: Strategy) {
        val proposed = repository.save(proposition(PropositionStanding.PROPOSED, "c1", confidence = 0.95))
        val agreed = repository.save(proposition(PropositionStanding.AGREED, "c2", confidence = 0.9))
        val agreedAgain = repository.save(proposition(PropositionStanding.AGREED, "c3", confidence = 0.5))

        sweep(kind)

        assertThat(stored(proposed).status).isEqualTo(PropositionStatus.ACTIVE)
        assertThat(stored(proposed).grounding).containsExactly("c1")
        assertThat(stored(agreed).status).isEqualTo(PropositionStatus.ACTIVE)
        assertThat(stored(agreed).grounding).containsExactlyInAnyOrder("c2", "c3")
        assertThat(stored(agreedAgain).status).isEqualTo(PropositionStatus.STALE)
    }

    @ParameterizedTest
    @EnumSource(Strategy::class)
    fun `the trace records an edge between standings as vetoed by the standing signal`(kind: Strategy) {
        val traceStore = InMemoryCollectorTraceStore()
        val strategy = when (kind) {
            Strategy.DUPLICATE -> DuplicateCollectorStrategy(traceStore = traceStore)
            Strategy.MULTI_SIGNAL -> MultiSignalCollectorStrategy(
                pairSources = listOf(VectorCandidatePairSource(repository)),
                scorers = listOf(VectorSignalScorer(), LexicalSignalScorer()),
                componentsFinder = InMemoryConnectedComponentsFinder(),
                traceStore = traceStore,
            )
        }
        val proposed = repository.save(proposition(PropositionStanding.PROPOSED, "c1"))
        val agreed = repository.save(proposition(PropositionStanding.AGREED, "c2"))

        val marks = strategy.mark(listOf(proposed, agreed), repository, CollectorRunContext("run-1", contextId))

        assertThat(marks).isEmpty()
        val edge = traceStore.edgesFor("run-1").single()
        assertThat(edge.vetoed).isTrue()
        assertThat(edge.signals.single { it.signal == "standing" }.explanation)
            .startsWith("different standings: ").contains("proposed").contains("agreed")
    }

    private companion object {
        const val TEXT = "Jonas Weber schlägt Malerbetrieb Nord vor."
    }
}
