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
import com.embabel.dice.operations.abstraction.PropositionAbstractor
import com.embabel.dice.operations.consolidation.AbstractionPass
import com.embabel.dice.operations.consolidation.ConsolidationPassResult
import com.embabel.dice.operations.consolidation.SessionConsolidationPass
import com.embabel.dice.proposition.DecayManager
import com.embabel.dice.proposition.LiveStandings
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.PropositionQuery
import com.embabel.dice.proposition.PropositionRepository
import com.embabel.dice.proposition.PropositionStatus
import org.slf4j.LoggerFactory

private val logger = LoggerFactory.getLogger("com.embabel.dice.projection.memory.DefaultMemoryMaintenanceOrchestrator")

/**
 * Default [MemoryMaintenanceOrchestrator]: runs consolidation, abstraction, retirement, and
 * optionally the mark-and-sweep collector as a four-stage pipeline.
 *
 * The consolidation and abstraction logic delegates to [SessionConsolidationPass] and
 * [AbstractionPass] respectively — they own the details of what changes. This orchestrator
 * just drives the sequence and persists results in the legacy per-step call shape so
 * [maintain]'s observable contract stays intact.
 *
 * A few intentional divergences from the dream-loop path worth knowing:
 * - Every qualifying entity group is re-abstracted on every [maintain] call with no level
 *   ceiling. The dream-loop's skip-covered idempotency guard has nothing to match here because
 *   [maintain] only ever sees the level-0 ACTIVE snapshot.
 * - The decay/retirement step **hard-deletes** propositions below [retireBelow], unlike the
 *   dream-loop which soft-transitions them to STALE by default. This preserves the original
 *   behavior for backward compatibility.
 *
 * Persistence is per-step, not transactional: the abstraction step saves each entity group as it
 * goes, so if a later group throws, earlier groups are already written. That's safe here because
 * [maintain] re-runs abstraction from the level-0 snapshot on every call, so the next call simply
 * re-processes whatever didn't finish — partial state heals itself rather than corrupting.
 *
 * @param repository Storage backend for propositions.
 * @param consolidator Decides how session propositions are folded into long-term memory.
 * @param abstractor Optional; synthesizes higher-level insights from entity groups.
 * @param abstractionThreshold Minimum propositions per entity group before abstraction runs.
 * @param abstractionTargetCount How many abstractions to generate per group.
 * @param retireBelow Hard-delete propositions whose effective confidence falls below this; null disables retirement.
 * @param retireDecayK Decay-rate multiplier used when computing effective confidence for retirement.
 * @param decayManager Optional; refreshes the store's materialised effective-confidence column right
 *   before retirement so the pushed-down below-threshold filter reads fresh values (see [retire]).
 *   Null for backends that compute effective confidence live (the in-memory store), where there is
 *   no column to refresh.
 * @param collector Optional mark-and-sweep collector run as the final stage; null disables it.
 */
data class DefaultMemoryMaintenanceOrchestrator(
    private val repository: PropositionRepository,
    private val consolidator: MemoryConsolidator,
    private val abstractor: PropositionAbstractor? = null,
    private val abstractionThreshold: Int = 5,
    private val abstractionTargetCount: Int = 3,
    private val retireBelow: Double? = null,
    private val retireDecayK: Double = Proposition.DEFAULT_DECAY_K,
    private val decayManager: DecayManager? = null,
    private val collector: CollectorRunner? = null,
) : MemoryMaintenanceOrchestrator {

    override fun maintain(
        contextId: ContextId,
        sessionPropositions: List<Proposition>,
    ): MaintenanceResult {
        // Consolidate session propositions (single source of truth: SessionConsolidationPass)
        val consolidation = consolidate(contextId, sessionPropositions)

        // Abstract entity groups (single source of truth: AbstractionPass)
        val (abstractions, superseded) = abstract(contextId)

        // Retire expired propositions (legacy hard delete; see class KDoc)
        val retired = retire(contextId)

        // Optionally run the mark-and-sweep collector when one is configured.
        // Default off; when null the behavior is identical to the three-stage pipeline.
        val collectorResult = collector?.run(contextId)

        logger.info(
            "Maintenance complete for {}: promoted={} reinforced={} merged={} abstractions={} superseded={} retired={} collectorApplied={}",
            contextId,
            consolidation?.promoted?.size ?: 0,
            consolidation?.reinforced?.size ?: 0,
            consolidation?.merged?.size ?: 0,
            abstractions.size,
            superseded.size,
            retired.size,
            collectorResult?.applied?.size ?: 0,
        )
        return MaintenanceResult(
            consolidation = consolidation,
            abstractions = abstractions,
            superseded = superseded,
            retired = retired,
            collectorResult = collectorResult,
        )
    }

    private fun consolidate(
        contextId: ContextId,
        sessionPropositions: List<Proposition>,
    ): ConsolidationResult? {
        if (sessionPropositions.isEmpty()) return null

        // The consolidator compares provenance, and a graph store's plain query leaves it out, so
        // a replay would look like new evidence without it.
        val existing = repository.query(
            PropositionQuery.Companion.forContextId(contextId)
                .withStatus(PropositionStatus.ACTIVE),
            withProvenance = true,
        )

        // SessionConsolidationPass is the single source of truth for *how* a session is folded into
        // long-term memory: it delegates verbatim to the injected consolidator (the identical
        // delegate the dream loop uses), adding no promote/reinforce/merge logic of its own. Because
        // that delegation is exactly one consolidate() call, maintain() makes that call once here to
        // recover the typed ConsolidationResult it must both surface in MaintenanceResult and persist
        // in the legacy per-list call shape, rather than invoking the (potentially LLM-backed)
        // consolidator a second time through the pass. The shared delegate keeps the two paths in
        // lockstep; see [SessionConsolidationPass].
        val result = consolidator.consolidate(sessionPropositions, existing)

        // Persist promoted, reinforced, merged and standing-change propositions in the legacy per-list call shape.
        repository.saveAll(result.promoted)
        repository.saveAll(result.reinforced)
        repository.saveAll(result.merged.map { it.result })
        repository.saveAll(result.standingChanges)

        return result
    }

    private fun abstract(contextId: ContextId): Pair<List<Proposition>, List<Proposition>> {
        val abstractor = this.abstractor ?: return emptyList<Proposition>() to emptyList()

        // The level-0-only snapshot is deliberate and load-bearing for the legacy contract: because
        // no higher-level propositions are ever in scope here, the AbstractionPass idempotency guard
        // (skip a group already covered by an existing higher-level proposition) has nothing to match
        // and is therefore an explicit no-op on this path. maintain() re-abstracts every qualifying
        // group on every call, as it did pre-refactor — it does NOT carry the dream-loop's
        // skip-covered semantics. Do not widen this query to include higher levels without revisiting
        // that contract.
        val active = repository.query(
            PropositionQuery.Companion.forContextId(contextId)
                .withStatus(PropositionStatus.ACTIVE)
                .withMaxLevel(0)
        )

        // Recover the per-entity grouping so abstraction runs per group, in the legacy granularity.
        // Each group is abstracted in isolation through its OWN AbstractionPass invocation, persisted
        // per group in the legacy call shape (one saveAll for the group's abstractions, one for its
        // superseded sources). A source that mentions two qualifying entities lands in both groups, so
        // it would be superseded once per group — we dedup the superseded sources by id below so such
        // a source is never saved or counted twice.
        // A side of an open standing chain waits, judged over the whole context: AbstractionPass sees
        // one entity's group at a time, which may not hold the chain's other side.
        val live = LiveStandings.inContext(repository, contextId, active)
        val entityGroups = active
            .filter { !live.inOpenChain(it) }
            .flatMap { prop -> prop.mentions.mapNotNull { it.resolvedId }.map { entityId -> entityId to prop } }
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, props) -> props.distinct() }
            .filter { (_, props) -> props.size >= abstractionThreshold }

        val allAbstractions = mutableListOf<Proposition>()
        val allSuperseded = mutableListOf<Proposition>()
        // Ids already retired this call, so a source shared across two entity groups is superseded
        // (saved and counted) exactly once.
        val supersededIds = HashSet<String>()

        // maxLevel = Int.MAX_VALUE preserves the pre-refactor "persist every abstraction the
        // abstractor returns" contract — maintain() applies no level ceiling. Any cap belongs only on
        // the dream-loop path, not here.
        val pass = AbstractionPass(
            abstractor = abstractor,
            abstractionThreshold = abstractionThreshold,
            abstractionTargetCount = abstractionTargetCount,
            maxLevel = Int.MAX_VALUE,
        )

        for ((_, propositions) in entityGroups) {
            val outcome = pass.run(contextId, propositions)
            if (outcome is ConsolidationPassResult.Failed) {
                throw outcome.cause
            }
            if (outcome !is ConsolidationPassResult.Changed) {
                continue
            }

            val groupAbstractions = outcome.propositionsToSave.filter { it.level > 0 }
            val groupSuperseded = outcome.propositionsToSave
                .filter { it.status == PropositionStatus.SUPERSEDED }
                .filter { supersededIds.add(it.id) }

            repository.saveAll(groupAbstractions)
            allAbstractions.addAll(groupAbstractions)

            repository.saveAll(groupSuperseded)
            allSuperseded.addAll(groupSuperseded)
        }

        return allAbstractions to allSuperseded
    }

    private fun retire(contextId: ContextId): List<Proposition> {
        val threshold = retireBelow ?: return emptyList()

        // At the default k the pushed filter reads the store's materialised effectiveConfidence column,
        // which nothing else in maintain() refreshes — so a proposition that decayed below the threshold
        // since the last sweep would be skipped, diverging from the always-live in-memory backend. Refresh
        // the column first (a cheap Cypher sweep on the graph backend, a no-op in memory). A non-default k
        // routes through live decay and doesn't read the column, so this refresh is only load-bearing for
        // the default-k path — but it's cheap and correct either way.
        decayManager?.materialize(contextId)

        // Push the below-threshold confidence filter into the store. When retireDecayK is the store's
        // default, the store filters on its materialised effectiveConfidence column; a non-default k
        // routes through the live-decay path (context + status pushed down, only the decay comparison
        // done in memory) — either way we don't load the whole ACTIVE set to filter it here.
        val toRetire = repository.query(
            PropositionQuery.forContextId(contextId)
                .withStatus(PropositionStatus.ACTIVE)
                .withBelowEffectiveConfidence(threshold)
                .withDecayK(retireDecayK)
        )

        for (prop in toRetire) {
            repository.delete(prop.id)
        }

        if (toRetire.isNotEmpty()) {
            logger.debug("Retired (hard-deleted) {} proposition(s) below confidence {} for {}", toRetire.size, threshold, contextId)
        }
        return toRetire
    }

    fun withAbstractor(abstractor: PropositionAbstractor): DefaultMemoryMaintenanceOrchestrator =
        copy(abstractor = abstractor)

    fun withAbstractionThreshold(threshold: Int): DefaultMemoryMaintenanceOrchestrator =
        copy(abstractionThreshold = threshold)

    fun withAbstractionTargetCount(targetCount: Int): DefaultMemoryMaintenanceOrchestrator =
        copy(abstractionTargetCount = targetCount)

    fun withRetireBelow(threshold: Double): DefaultMemoryMaintenanceOrchestrator =
        copy(retireBelow = threshold)

    fun withRetireDecayK(k: Double): DefaultMemoryMaintenanceOrchestrator =
        copy(retireDecayK = k)

    /** Attach the decay manager whose sweep refreshes the materialised column before retirement runs. */
    fun withDecayManager(decayManager: DecayManager): DefaultMemoryMaintenanceOrchestrator =
        copy(decayManager = decayManager)

    fun withCollector(collector: CollectorRunner): DefaultMemoryMaintenanceOrchestrator =
        copy(collector = collector)
}
