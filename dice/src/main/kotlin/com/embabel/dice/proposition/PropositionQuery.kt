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
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonProperty
import java.time.Duration
import java.time.Instant

/**
 * Composable query specification for propositions.
 *
 * **Important**: Always start with a scoped factory method to avoid accidentally
 * querying all propositions. Use [againstContext] or [forContextId] as the entry point.
 *
 * Kotlin usage (direct construction with defaults):
 * ```kotlin
 * val query = PropositionQuery(
 *     contextId = sessionContext,
 *     entityId = "user-123",
 *     minLevel = 0,
 *     orderBy = OrderBy.EFFECTIVE_CONFIDENCE_DESC,
 * )
 * ```
 *
 * Java usage (builder pattern via withers):
 * ```java
 * PropositionQuery query = PropositionQuery.againstContext("session-123")
 *     .withEntityId("user-123")
 *     .withMinLevel(0)
 *     .withOrderBy(OrderBy.EFFECTIVE_CONFIDENCE_DESC);
 * ```
 */
data class PropositionQuery(
    // Scope filters
    @get:JsonProperty("contextId")
    val contextId: ContextId? = null,
    val entityId: String? = null,
    val anyEntityIds: List<String>? = null,
    val allEntityIds: List<String>? = null,

    // Status and level filters
    val statuses: Set<PropositionStatus>? = null,
    val minLevel: Int? = null,
    val maxLevel: Int? = null,

    // Temporal filters
    val createdAfter: Instant? = null,
    val createdBefore: Instant? = null,
    val revisedAfter: Instant? = null,
    val revisedBefore: Instant? = null,
    val accessedAfter: Instant? = null,
    val accessedBefore: Instant? = null,

    // Raw confidence filter — "was this ever reliable?", independent of decay/age. Membership
    // should generally be gated on this, not on the decayed value below: a stable, high-confidence
    // fact stays resident even once it has decayed; decay is a ranking signal, not an eviction one.
    val minConfidence: Double? = null,

    // Confidence filters (with decay)
    val minEffectiveConfidence: Double? = null,
    val effectiveConfidenceAsOf: Instant? = null,
    val decayK: Double = Proposition.DEFAULT_DECAY_K,

    // Importance filter
    val minImportance: Double? = null,

    // Reinforcement filter
    val minReinforceCount: Int? = null,

    // Trust filter (reads the cached trust score from proposition metadata)
    val minTrustScore: Double? = null,

    // Pinned filter: true = only pinned, false = only unpinned, null = either
    val pinned: Boolean? = null,

    // Ordering and limits
    val orderBy: OrderBy = OrderBy.NONE,
    val limit: Int? = null,

    // Upper confidence bound: keep only propositions whose effective confidence is STRICTLY below
    // this (mirrors [minEffectiveConfidence]'s >= as a strict <). Decays with the same [decayK] /
    // [effectiveConfidenceAsOf]. Appended after [limit] so existing positional call sites are unaffected.
    val belowEffectiveConfidence: Double? = null,

    // Metadata filter: every entry must be on the proposition as a String metadata value equal to
    // the given value. Null or empty means no metadata filter. Appended last so existing positional
    // call sites are unaffected.
    val metadataEquals: Map<String, String>? = null,
) {

    init {
        // Java callers can pass a map holding nulls; refuse them so no store has to decide what a
        // null comparison means.
        (metadataEquals as Map<*, *>?)?.forEach { (key, value) ->
            require(key != null && value != null) { "metadataEquals must not contain null keys or values" }
        }
    }

    /** Keeps the constructor from before [metadataEquals] existed so code compiled against it still links. */
    @Deprecated("Kept for binary compatibility only", level = DeprecationLevel.HIDDEN)
    constructor(
        contextId: ContextId? = null,
        entityId: String? = null,
        anyEntityIds: List<String>? = null,
        allEntityIds: List<String>? = null,
        statuses: Set<PropositionStatus>? = null,
        minLevel: Int? = null,
        maxLevel: Int? = null,
        createdAfter: Instant? = null,
        createdBefore: Instant? = null,
        revisedAfter: Instant? = null,
        revisedBefore: Instant? = null,
        accessedAfter: Instant? = null,
        accessedBefore: Instant? = null,
        minConfidence: Double? = null,
        minEffectiveConfidence: Double? = null,
        effectiveConfidenceAsOf: Instant? = null,
        decayK: Double = Proposition.DEFAULT_DECAY_K,
        minImportance: Double? = null,
        minReinforceCount: Int? = null,
        minTrustScore: Double? = null,
        pinned: Boolean? = null,
        orderBy: OrderBy = OrderBy.NONE,
        limit: Int? = null,
        belowEffectiveConfidence: Double? = null,
    ) : this(
        contextId,
        entityId,
        anyEntityIds,
        allEntityIds,
        statuses,
        minLevel,
        maxLevel,
        createdAfter,
        createdBefore,
        revisedAfter,
        revisedBefore,
        accessedAfter,
        accessedBefore,
        minConfidence,
        minEffectiveConfidence,
        effectiveConfidenceAsOf,
        decayK,
        minImportance,
        minReinforceCount,
        minTrustScore,
        pinned,
        orderBy,
        limit,
        belowEffectiveConfidence,
        null,
    )

    /** Keeps the copy from before [metadataEquals] existed; the metadata filter carries over unchanged. */
    @Deprecated("Kept for binary compatibility only", level = DeprecationLevel.HIDDEN)
    fun copy(
        contextId: ContextId? = this.contextId,
        entityId: String? = this.entityId,
        anyEntityIds: List<String>? = this.anyEntityIds,
        allEntityIds: List<String>? = this.allEntityIds,
        statuses: Set<PropositionStatus>? = this.statuses,
        minLevel: Int? = this.minLevel,
        maxLevel: Int? = this.maxLevel,
        createdAfter: Instant? = this.createdAfter,
        createdBefore: Instant? = this.createdBefore,
        revisedAfter: Instant? = this.revisedAfter,
        revisedBefore: Instant? = this.revisedBefore,
        accessedAfter: Instant? = this.accessedAfter,
        accessedBefore: Instant? = this.accessedBefore,
        minConfidence: Double? = this.minConfidence,
        minEffectiveConfidence: Double? = this.minEffectiveConfidence,
        effectiveConfidenceAsOf: Instant? = this.effectiveConfidenceAsOf,
        decayK: Double = this.decayK,
        minImportance: Double? = this.minImportance,
        minReinforceCount: Int? = this.minReinforceCount,
        minTrustScore: Double? = this.minTrustScore,
        pinned: Boolean? = this.pinned,
        orderBy: OrderBy = this.orderBy,
        limit: Int? = this.limit,
        belowEffectiveConfidence: Double? = this.belowEffectiveConfidence,
    ): PropositionQuery = copy(
        contextId = contextId,
        entityId = entityId,
        anyEntityIds = anyEntityIds,
        allEntityIds = allEntityIds,
        statuses = statuses,
        minLevel = minLevel,
        maxLevel = maxLevel,
        createdAfter = createdAfter,
        createdBefore = createdBefore,
        revisedAfter = revisedAfter,
        revisedBefore = revisedBefore,
        accessedAfter = accessedAfter,
        accessedBefore = accessedBefore,
        minConfidence = minConfidence,
        minEffectiveConfidence = minEffectiveConfidence,
        effectiveConfidenceAsOf = effectiveConfidenceAsOf,
        decayK = decayK,
        minImportance = minImportance,
        minReinforceCount = minReinforceCount,
        minTrustScore = minTrustScore,
        pinned = pinned,
        orderBy = orderBy,
        limit = limit,
        belowEffectiveConfidence = belowEffectiveConfidence,
    )

    /**
     * Ordering options for query results.
     */
    enum class OrderBy {
        NONE,
        EFFECTIVE_CONFIDENCE_DESC,
        CREATED_DESC,
        REVISED_DESC,
        LAST_ACCESSED_DESC,
        REINFORCE_COUNT_DESC,
        IMPORTANCE_DESC,
    }

    // ========================================================================
    // Java-friendly accessors (ContextId is an inline class, so getter is mangled)
    // ========================================================================

    /**
     * Get the context ID value as a String (Java-friendly).
     */
    @JsonIgnore
    fun getContextIdValue(): String? = contextId?.value

    // ========================================================================
    // Wither methods for Java-friendly builder pattern
    // ========================================================================

    fun withContextId(contextId: ContextId): PropositionQuery = copy(contextId = contextId)

    fun withContextIdValue(contextIdValue: String): PropositionQuery = copy(contextId = ContextId(contextIdValue))

    fun withEntityId(entityId: String): PropositionQuery = copy(entityId = entityId)

    fun withAnyEntity(vararg entityIds: String) = copy(anyEntityIds = entityIds.toList())

    fun withAnyEntityIds(entityIds: List<String>) = copy(anyEntityIds = entityIds)

    fun withAllEntities(vararg entityIds: String) = copy(allEntityIds = entityIds.toList())

    fun withAllEntityIds(entityIds: List<String>) = copy(allEntityIds = entityIds)

    fun withStatus(status: PropositionStatus): PropositionQuery = withStatuses(setOf(status))

    fun withStatuses(statuses: Set<PropositionStatus>): PropositionQuery = copy(statuses = statuses)

    fun withStatuses(vararg statuses: PropositionStatus): PropositionQuery = copy(statuses = statuses.toSet())

    fun withMinLevel(minLevel: Int): PropositionQuery = copy(minLevel = minLevel)

    fun withMaxLevel(maxLevel: Int): PropositionQuery = copy(maxLevel = maxLevel)

    fun withCreatedAfter(createdAfter: Instant): PropositionQuery = copy(createdAfter = createdAfter)

    fun withCreatedBefore(createdBefore: Instant): PropositionQuery = copy(createdBefore = createdBefore)

    fun withCreatedBetween(start: Instant, end: Instant): PropositionQuery =
        copy(createdAfter = start, createdBefore = end)

    fun withRevisedAfter(revisedAfter: Instant): PropositionQuery = copy(revisedAfter = revisedAfter)

    fun withRevisedBefore(revisedBefore: Instant): PropositionQuery = copy(revisedBefore = revisedBefore)

    fun withRevisedBetween(start: Instant, end: Instant): PropositionQuery =
        copy(revisedAfter = start, revisedBefore = end)

    fun withAccessedAfter(accessedAfter: Instant): PropositionQuery = copy(accessedAfter = accessedAfter)

    fun withAccessedBefore(accessedBefore: Instant): PropositionQuery = copy(accessedBefore = accessedBefore)

    fun withAccessedBetween(start: Instant, end: Instant): PropositionQuery =
        copy(accessedAfter = start, accessedBefore = end)

    /**
     * Filter to propositions accessed within the given duration from now.
     *
     * @param duration How far back to look
     * @return Query with accessedAfter set to now minus duration
     */
    fun accessedSince(duration: Duration): PropositionQuery =
        copy(accessedAfter = Instant.now().minus(duration))

    /**
     * Filter to propositions created within the given duration from now.
     *
     * Example:
     * ```kotlin
     * query.createdSince(Duration.ofHours(1))  // last hour
     * query.createdSince(Duration.ofDays(7))   // last week
     * ```
     *
     * @param duration How far back to look
     * @return Query with createdAfter set to now minus duration
     */
    fun createdSince(duration: Duration): PropositionQuery =
        copy(createdAfter = Instant.now().minus(duration))

    /**
     * Filter to propositions revised within the given duration from now.
     *
     * @param duration How far back to look
     * @return Query with revisedAfter set to now minus duration
     */
    fun revisedSince(duration: Duration): PropositionQuery =
        copy(revisedAfter = Instant.now().minus(duration))

    /**
     * Filter on raw (un-decayed) confidence — "was this ever reliable?". Use this for membership /
     * eager-inclusion gates; use [withMinEffectiveConfidence] (or [orderedByEffectiveConfidence]) for
     * ranking, so decay lowers a fact's position without evicting it.
     */
    fun withMinConfidence(threshold: Double): PropositionQuery =
        copy(minConfidence = threshold)

    fun withMinEffectiveConfidence(threshold: Double): PropositionQuery =
        copy(minEffectiveConfidence = threshold)

    /** Keep only propositions whose effective confidence is strictly below [threshold]. */
    fun withBelowEffectiveConfidence(threshold: Double): PropositionQuery =
        copy(belowEffectiveConfidence = threshold)

    /**
     * Keep only propositions whose metadata holds [value] under [key] as a String. Adds to any
     * metadata filter already set; a second call with the same key replaces its value.
     */
    fun withMetadata(key: String, value: String): PropositionQuery =
        copy(metadataEquals = (metadataEquals ?: emptyMap()) + (key to value))

    /**
     * Keep only propositions whose metadata holds every entry of [metadata], each as a String.
     * Replaces any metadata filter already set; an empty map removes it.
     */
    fun withMetadataEquals(metadata: Map<String, String>): PropositionQuery =
        copy(metadataEquals = metadata.toMap().ifEmpty { null })

    fun withEffectiveConfidenceAsOf(asOf: Instant): PropositionQuery =
        copy(effectiveConfidenceAsOf = asOf)

    fun withDecayK(k: Double): PropositionQuery = copy(decayK = k)

    fun withMinImportance(threshold: Double): PropositionQuery = copy(minImportance = threshold)

    fun withMinReinforceCount(count: Int): PropositionQuery = copy(minReinforceCount = count)

    fun withMinTrustScore(threshold: Double): PropositionQuery = copy(minTrustScore = threshold)

    /** Restrict to pinned (`true`) or unpinned (`false`) propositions. */
    fun withPinned(pinned: Boolean = true): PropositionQuery = copy(pinned = pinned)

    fun withOrderBy(orderBy: OrderBy): PropositionQuery = copy(orderBy = orderBy)

    fun orderedByEffectiveConfidence(): PropositionQuery =
        copy(orderBy = OrderBy.EFFECTIVE_CONFIDENCE_DESC)

    fun orderedByCreated(): PropositionQuery =
        copy(orderBy = OrderBy.CREATED_DESC)

    fun orderedByRevised(): PropositionQuery =
        copy(orderBy = OrderBy.REVISED_DESC)

    fun orderedByLastAccessed(): PropositionQuery =
        copy(orderBy = OrderBy.LAST_ACCESSED_DESC)

    fun orderedByReinforceCount(): PropositionQuery =
        copy(orderBy = OrderBy.REINFORCE_COUNT_DESC)

    fun orderedByImportance(): PropositionQuery =
        copy(orderBy = OrderBy.IMPORTANCE_DESC)

    fun withLimit(limit: Int): PropositionQuery = copy(limit = limit)

    companion object {

        /**
         * Create a query scoped to a context.
         */
        @JvmStatic
        infix fun forContextId(contextId: ContextId): PropositionQuery =
            PropositionQuery(contextId = contextId)

        /**
         * Create a query scoped to a context (Java-friendly).
         */
        @JvmStatic
        infix fun againstContext(contextIdValue: String): PropositionQuery =
            PropositionQuery(contextId = ContextId(contextIdValue))

        /**
         * Create a query for propositions mentioning a specific entity.
         */
        @JvmStatic
        infix fun mentioningEntity(entityId: String): PropositionQuery =
            PropositionQuery(entityId = entityId)

        /**
         * Create a query for propositions mentioning all of the given entities (AND).
         */
        @JvmStatic
        fun mentioningAllEntities(vararg entityIds: String): PropositionQuery =
            PropositionQuery(allEntityIds = entityIds.toList())

        /**
         * Create a query for propositions mentioning any of the given entities (OR).
         */
        @JvmStatic
        fun mentioningAnyEntity(vararg entityIds: String): PropositionQuery =
            PropositionQuery(anyEntityIds = entityIds.toList())
    }
}
