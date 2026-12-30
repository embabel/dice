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

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import com.embabel.agent.core.ContextId
import com.embabel.agent.rag.model.Retrievable
import tools.jackson.databind.annotation.JsonDeserialize
import com.embabel.common.core.types.ZeroToOne
import com.embabel.dice.common.DiceMetadataKeys
import com.embabel.dice.provenance.ProvenanceEntry
import com.embabel.dice.provenance.ProvenanceEvidenceKey
import com.embabel.dice.temporal.TemporalMetadata
import org.jetbrains.annotations.ApiStatus
import java.time.Instant
import java.util.*

/**
 * The lifecycle status of a proposition.
 */
enum class PropositionStatus {

    /** Current belief, actively used for queries and projections */
    ACTIVE,

    /** Refined by a more specific proposition */
    SUPERSEDED,

    /** Conflicting evidence reduced confidence to ~0 */
    CONTRADICTED,

    /** Successfully projected to typed graph (Neo4j/Prolog) */
    PROMOTED,

    /**
     * Effective confidence has decayed below the staleness threshold.
     *
     * Excluded from standard retrieval but preserved for inspection and potential revival.
     * Staleness does NOT imply contradicting evidence (use [CONTRADICTED] for that), and
     * re-reinforcement can lift a STALE proposition back to [ACTIVE].
     */
    @ApiStatus.Experimental
    STALE,

    /**
     * Held out of use by schema governance until a person looks.
     *
     * A drift sweep puts a proposition here when a schema change stranded the entity types it
     * mentions. It reads like [STALE] to anything filtering on [ACTIVE], and the difference is who
     * owns it: decay reaches [STALE] on its own and can lift a proposition back out on its own,
     * while nothing automatic touches a quarantined proposition. Lifecycle policies leave it alone
     * — no decay transition, no revival, no contradiction-resolution move — and the one way out is
     * an explicit release, which restores the status the proposition carried before quarantine.
     *
     * The reason it was held is on the proposition, under
     * `DiceMetadataKeys.QUARANTINE_REASON`.
     */
    @ApiStatus.Experimental
    QUARANTINED
}

/**
 * A proposition is a natural language statement with typed entity mentions.
 * Propositions are the system of record - all other representations
 * (Neo4j relationships, Prolog facts, vector embeddings) derive from them.
 *
 * **Design: One Proposition = One Relationship**
 *
 * Each proposition should express a single fact with at most two entity mentions
 * (SUBJECT and OBJECT). This maps cleanly to graph relationships during promotion.
 * Complex sentences with multiple relationships should be extracted as multiple
 * propositions during the extraction stage.
 *
 * @property id Unique identifier for this proposition
 * @property contextId The context in which this proposition is relevant
 * @property text The statement in natural language (e.g., "Jim is an expert in GOAP")
 * @property mentions Entity references within the text (typically 1-2, with SUBJECT/OBJECT roles)
 * @property confidence LLM-generated certainty (0.0-1.0)
 * @property decay Staleness rate (0.0-1.0). High decay = information becomes stale quickly
 * @property importance How much this fact matters (0.0-1.0). Orthogonal to confidence.
 * @property reasoning LLM explanation for why this was extracted
 * @property grounding Chunk IDs that support this proposition
 * @property created When the proposition was first created
 * @property contentRevised When the proposition's content last changed (text, mentions,
 *   confidence). This is the decay anchor: [effectiveConfidence] measures age from here.
 * @property metadataRevised When the proposition's administrative metadata last changed
 *   (status, grounding, temporal, pinned). Does NOT reset the decay clock.
 * @property pinned When true, the proposition is exempt from decay-driven sweeps
 *   (a sweep-protected tier). Defaults to false.
 * @property status Current lifecycle status
 * @property level Abstraction level: 0 = raw observation, 1+ = derived abstraction
 * @property sourceIds IDs of propositions this was abstracted from (empty for level 0)
 * @property reinforceCount How many times this proposition has been merged or reinforced.
 *   Provides a frequency/importance signal complementary to confidence and decay.
 * @property temporal Optional bitemporal metadata (observed/valid time, supersession,
 *   contradiction). Null when temporal correctness is not tracked for this proposition.
 * @property provenanceEntries Rich grounding entries linking this proposition to source
 *   material via [com.embabel.dice.provenance.SourceLocator]. Complements the legacy
 *   chunk-id-only [grounding] list.
 * @property standing Where what the proposition says stands: one of the words of the application's
 *   [StandingVocabulary] (mail's by default: asked, proposed, agreed, declined, under review, done, or a
 *   plain fact), with its [StandingStage]. Null when nobody said, which is so for every proposition
 *   stored before this field existed and for extraction that does not ask (Dice's default prompt).
 *   A proposal is not a decision: "Jonas proposes Malerbetrieb Nord" and "Jonas chose Malerbetrieb
 *   Nord" differ only here when the text is short.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class Proposition(
    override val id: String = UUID.randomUUID().toString(),
    @get:JsonProperty("contextId")
    val contextId: ContextId,
    val text: String,
    override val mentions: List<EntityMention>,
    override val confidence: ZeroToOne,
    override val decay: ZeroToOne = 0.0,
    override val importance: ZeroToOne = 0.5,
    val reasoning: String? = null,
    override val grounding: List<String> = emptyList(),
    val created: Instant = Instant.now(),
    val contentRevised: Instant = Instant.now(),
    val metadataRevised: Instant = Instant.now(),
    val pinned: Boolean = false,
    // Defaults to contentRevised, not a fresh "now" — an untouched proposition hasn't been
    // accessed since its content was last set, so the DECAYING decay anchor (max of the two,
    // see effectiveConfidenceAt) starts equal to contentRevised instead of masking age with a
    // spuriously fresh access time.
    val lastAccessed: Instant = contentRevised,
    val status: PropositionStatus = PropositionStatus.ACTIVE,
    val level: Int = 0,
    val sourceIds: List<String> = emptyList(),
    val reinforceCount: Int = 0,
    override val metadata: Map<String, Any> = emptyMap(),
    override val uri: String? = null,
    val temporal: TemporalMetadata? = null,
    val provenanceEntries: List<ProvenanceEntry> = emptyList(),
    // Left out of the JSON when null, so a stored file without standings is written as before. An
    // unknown word reads as null, so a file a later version wrote still opens.
    @get:ApiStatus.Experimental
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    @field:JsonDeserialize(using = StoredStandingDeserializer::class)
    val standing: PropositionStanding? = null,
) : Derivation, ReferencesEntities, Retrievable {

    /** The constructor as it was before [standing], kept so code compiled against it still links. */
    constructor(
        id: String,
        contextId: ContextId,
        text: String,
        mentions: List<EntityMention>,
        confidence: ZeroToOne,
        decay: ZeroToOne,
        importance: ZeroToOne,
        reasoning: String?,
        grounding: List<String>,
        created: Instant,
        contentRevised: Instant,
        metadataRevised: Instant,
        pinned: Boolean,
        lastAccessed: Instant,
        status: PropositionStatus,
        level: Int,
        sourceIds: List<String>,
        reinforceCount: Int,
        metadata: Map<String, Any>,
        uri: String?,
        temporal: TemporalMetadata?,
        provenanceEntries: List<ProvenanceEntry>,
    ) : this(
        id = id, contextId = contextId, text = text, mentions = mentions, confidence = confidence, decay = decay,
        importance = importance, reasoning = reasoning, grounding = grounding, created = created,
        contentRevised = contentRevised, metadataRevised = metadataRevised, pinned = pinned,
        lastAccessed = lastAccessed, status = status, level = level, sourceIds = sourceIds,
        reinforceCount = reinforceCount, metadata = metadata, uri = uri, temporal = temporal,
        provenanceEntries = provenanceEntries, standing = null,
    )

    /**
     * Java-friendly accessor for the context id as a plain string. It is a convenience
     * only, so it stays out of the JSON. The context is written once, under `contextId`.
     */
    @get:JvmName("getContextIdValue")
    @get:JsonIgnore
    val contextIdValue: String get() = contextId.value

    /**
     * Legacy alias for the last-updated timestamp. Retained for backward
     * compatibility (existing readers and JSON serialization) as a read-only
     * computed property equal to [contentRevised]. Because it is a body-level
     * getter, it is excluded from `copy()`/`equals`/`hashCode`.
     */
    @Deprecated(
        "Use contentRevised (decay anchor) or metadataRevised (admin touch)",
        ReplaceWith("contentRevised"),
    )
    val revised: Instant get() = contentRevised

    /**
     * The most recent update of any kind — the later of [contentRevised] and [metadataRevised].
     * Use for "last touched / recently updated" ordering, where an administrative touch (status
     * change, pin, re-grounding) should still count as activity. Distinct from [contentRevised],
     * the decay anchor, which deliberately ignores administrative touches. Body-level getter:
     * excluded from `copy()`/`equals`/`hashCode`.
     */
    val lastTouched: Instant get() = maxOf(contentRevised, metadataRevised)

    /**
     * When the text, mentions, confidence or standing of this claim last changed. The reviser's merge, a
     * reinforcement and a contradiction count when they change the confidence.
     *
     * The time is the one stored in the [DiceMetadataKeys.CONTENT_REVISED] entry. Null when no
     * revision is recorded or the entry does not hold a time. It is independent of
     * [contentRevised], which also moves when a reinforcement leaves the content as it was, since
     * that time is the decay anchor. Left out of JSON, since the metadata entry already carries it.
     *
     * A Kotlin `copy(id = ...)` keeps the entry. When copying into a new claim, remove
     * [DiceMetadataKeys.CONTENT_REVISED] from the metadata, or use `toDraft().withId(...)`.
     */
    @get:JsonIgnore
    val lastContentRevision: Instant?
        get() = ContentRevisions.recordedAt(metadata)

    /**
     * Create a copy with updated text. Resets the decay clock (content anchor), and records a
     * content revision when the text differs.
     */
    fun withText(newText: String): Proposition = revisedAt(Instant.now(), newText != text) { copy(text = newText) }

    /**
     * Stamps [contentRevised] on a changed copy and records a revision when something changed.
     *
     * @param now the time to stamp
     * @param changed whether the text, mentions, confidence or standing differ from this proposition's
     * @param change makes the changed copy
     * @return the copy, stamped, with a revision recorded at [now] when [changed]
     */
    private inline fun revisedAt(now: Instant, changed: Boolean, change: () -> Proposition): Proposition {
        val stamped = change().copy(contentRevised = now)
        return if (changed) ContentRevisions.record(stamped, now) else stamped
    }

    companion object {

        /**
         * @Semantic annotation key for the natural language predicate of the proposition.
         */
        const val PREDICATE = "predicate"

        /**
         * The decay-rate multiplier `k` that [effectiveConfidence], [effectiveConfidenceAt] and
         * [withDecayApplied] use when the caller passes none. It is 2.0, the value from the GUM paper.
         */
        const val DEFAULT_DECAY_K: Double = 2.0

        /**
         * Java-friendly factory method to create a Proposition.
         */
        @JvmStatic
        @JvmOverloads
        fun create(
            id: String,
            contextIdValue: String,
            text: String,
            mentions: List<EntityMention>,
            confidence: Double,
            decay: Double,
            importance: Double = 0.5,
            reasoning: String?,
            grounding: List<String>,
            created: Instant,
            revised: Instant,
            // Defaults to revised (== contentRevised below), matching the primary constructor's
            // default — see the comment there.
            lastAccessed: Instant = revised,
            status: PropositionStatus,
            level: Int = 0,
            sourceIds: List<String> = emptyList(),
            reinforceCount: Int = 0,
            metadata: Map<String, Any> = emptyMap(),
            uri: String? = null,
            temporal: TemporalMetadata? = null,
            provenanceEntries: List<ProvenanceEntry> = emptyList(),
            contentRevised: Instant = revised,
            metadataRevised: Instant = revised,
            pinned: Boolean = false,
            standing: PropositionStanding? = null,
        ): Proposition = Proposition(
            id = id,
            contextId = ContextId(contextIdValue),
            text = text,
            mentions = mentions,
            confidence = confidence,
            decay = decay,
            importance = importance,
            reasoning = reasoning,
            grounding = grounding,
            created = created,
            contentRevised = contentRevised,
            metadataRevised = metadataRevised,
            pinned = pinned,
            lastAccessed = lastAccessed,
            status = status,
            level = level,
            sourceIds = sourceIds,
            reinforceCount = reinforceCount,
            metadata = metadata,
            uri = uri,
            temporal = temporal,
            provenanceEntries = provenanceEntries,
            standing = standing,
        )

        /**
         * Builds a proposition from a block that sets its other values.
         *
         * @param contextId the context the proposition belongs to
         * @param text the statement in natural language
         * @param confidence how certain the statement is, from 0.0 to 1.0
         * @param block sets the other values, such as mentions, grounding and decay
         * @return the built proposition
         * @throws IllegalArgumentException when a value is out of range
         */
        @JvmSynthetic
        operator fun invoke(
            contextId: ContextId,
            text: String,
            confidence: ZeroToOne,
            block: PropositionDraftBuilder.() -> Unit,
        ): Proposition =
            PropositionDraftBuilder(PropositionDraft.of(contextId, text, confidence))
                .apply(block)
                .build()
                .toProposition()

        /**
         * Starts a draft of a proposition that Java code fills in with named steps.
         *
         * @param contextIdValue the context the proposition belongs to
         * @param text the statement in natural language
         * @param confidence how certain the statement is, from 0.0 to 1.0
         * @return a draft with every other value at its default
         * @throws IllegalArgumentException if contextIdValue is blank
         */
        @JvmStatic
        fun draft(contextIdValue: String, text: String, confidence: Double): PropositionDraft =
            PropositionDraft.of(ContextId(contextIdValue), text, confidence)
    }

    init {
        require(confidence in 0.0..1.0) { "Confidence must be between 0.0 and 1.0" }
        require(decay in 0.0..1.0) { "Decay must be between 0.0 and 1.0" }
        require(importance in 0.0..1.0) { "Importance must be between 0.0 and 1.0" }
        require(level >= 0) { "Level must be non-negative" }
        require(level == 0 || sourceIds.isNotEmpty()) { "Abstracted propositions (level > 0) must have sourceIds" }
        require(reinforceCount >= 0) { "reinforceCount must be non-negative" }
    }

    override fun embeddableValue(): String {
        return text
    }

    override fun infoString(verbose: Boolean?, indent: Int): String {
        val mentionStr = mentions.joinToString(", ") { it.infoString(verbose) }
        return if (verbose == true) {
            "Proposition(text=\"$text\", mentions=[$mentionStr], conf=$confidence, importance=$importance, status=$status)"
        } else {
            "Proposition(\"$text\" [$mentionStr])"
        }
    }

    /**
     * Create a copy with updated mentions.
     */
    fun withResolvedMentions(resolvedMentions: List<EntityMention>): Proposition =
        revisedAt(Instant.now(), resolvedMentions != mentions) { copy(mentions = resolvedMentions) }

    /**
     * Create a copy with updated status. Administrative change: touches only
     * metadataRevised and preserves the decay clock (contentRevised).
     */
    fun withStatus(newStatus: PropositionStatus): Proposition =
        copy(status = newStatus, metadataRevised = Instant.now())

    /**
     * Create a copy with the pin flag set. Administrative change: touches only
     * metadataRevised and preserves the decay clock (contentRevised).
     */
    fun withPinned(pinned: Boolean): Proposition =
        copy(pinned = pinned, metadataRevised = Instant.now())

    /**
     * Create a copy with another standing. A change of standing ("proposed" to "agreed") is new
     * content: it resets the decay clock and records a content revision when the standing differs.
     */
    @ApiStatus.Experimental
    fun withStanding(newStanding: PropositionStanding?): Proposition =
        revisedAt(Instant.now(), newStanding != standing) { copy(standing = newStanding) }

    /**
     * Create a copy with adjusted confidence.
     */
    fun withConfidence(newConfidence: Double): Proposition {
        require(newConfidence in 0.0..1.0) { "Confidence must be between 0.0 and 1.0" }
        return revisedAt(Instant.now(), newConfidence != confidence) { copy(confidence = newConfidence) }
    }

    /**
     * Create a copy with additional grounding.
     */
    fun withGrounding(chunkIds: List<String>): Proposition =
        copy(grounding = (grounding + chunkIds).distinct(), metadataRevised = Instant.now())

    /**
     * Create a copy with the given temporal metadata.
     */
    fun withTemporal(temporal: TemporalMetadata): Proposition =
        copy(temporal = temporal, metadataRevised = Instant.now())

    /**
     * Create a copy with additional rich grounding entries (appended, deduplicated).
     */
    fun withProvenanceEntries(entries: List<ProvenanceEntry>): Proposition =
        copy(provenanceEntries = (provenanceEntries + entries).distinct(), metadataRevised = Instant.now())

    /**
     * Create a copy whose provenance is exactly [entries], replacing any existing entries.
     */
    fun withProvenance(entries: List<ProvenanceEntry>): Proposition =
        copy(provenanceEntries = entries.distinct(), metadataRevised = Instant.now())

    /**
     * Fold another proposition's evidence onto this one: grounding, provenance entries, and
     * source ids, all appended and deduplicated. Bumps [reinforceCount] by one — treating the
     * absorbed proposition as a single fresh confirmation, not `+ other.reinforceCount` (which
     * would double-count whatever it had already been reinforced by).
     *
     * Idempotent: if [other]'s grounding, provenance, and source ids are already all present
     * here, this is a repeat of an already-applied absorption (e.g. a rerun after the other side
     * of a two-step merge failed to save), so the [reinforceCount] bump is skipped.
     *
     * @param other the proposition whose evidence is being folded into this one
     * @return a copy of this proposition carrying the union of both propositions' evidence
     */
    fun absorbEvidence(other: Proposition): Proposition {
        val alreadyContained = grounding.containsAll(other.grounding) &&
            provenanceEntries.containsAll(other.provenanceEntries) &&
            sourceIds.containsAll(other.sourceIds)
        return withGrounding(other.grounding)
            .withProvenanceEntries(other.provenanceEntries)
            .copy(
                sourceIds = (sourceIds + other.sourceIds).distinct(),
                reinforceCount = if (alreadyContained) reinforceCount else reinforceCount + 1,
            )
    }

    /**
     * Create a copy with exactly [groundingToRemove], [provenanceRefsToRemove] and
     * [sourceIdsToRemove] taken out of this proposition's evidence — the inverse of
     * [absorbEvidence] for one loser's contribution. Provenance refs use the shared evidence-key
     * contract so current refs identify one full entry while legacy locator refs match only
     * revisionless evidence.
     *
     * Callers subtracting one collapsed member's evidence from a survivor that absorbed several
     * members must first drop any ref another still-retired member also contributed, or this
     * would strip evidence that member still needs. This method does the removal only — that
     * "still needed by someone else" check belongs to the caller, which has visibility across
     * all retired members of the collapse.
     */
    fun withoutFoldedEvidence(
        groundingToRemove: List<String>,
        provenanceRefsToRemove: List<String>,
        sourceIdsToRemove: List<String>,
    ): Proposition {
        val provenanceRefSet = provenanceRefsToRemove.toSet()
        return copy(
            grounding = grounding - groundingToRemove.toSet(),
            provenanceEntries = provenanceEntries.filterNot { entry ->
                provenanceRefSet.any { ProvenanceEvidenceKey.matches(entry, it) }
            },
            sourceIds = sourceIds - sourceIdsToRemove.toSet(),
            metadataRevised = Instant.now(),
        )
    }

    /**
     * Create a copy with an additional (or replaced) metadata entry.
     *
     * Administrative change: touches only [metadataRevised] and deliberately
     * preserves the decay clock ([contentRevised]). Use this to cache derived
     * annotations (e.g. a trust score) without re-anchoring decay.
     */
    fun withMetadataValue(key: String, value: Any): Proposition =
        copy(metadata = metadata + (key to value), metadataRevised = Instant.now())

    /**
     * Calculate the effective confidence after applying time-based decay.
     * Uses exponential decay formula from GUM paper: γ = exp(-decay * k * age_days)
     *
     * @param k Decay rate multiplier (defaults to [DEFAULT_DECAY_K])
     * @return Effective confidence after decay
     */
    @JvmOverloads
    fun effectiveConfidence(k: Double = DEFAULT_DECAY_K): Double =
        effectiveConfidenceAt(Instant.now(), k)

    /**
     * Calculate the effective confidence as of a specific point in time.
     * Useful for historical analysis where you want to know what the
     * confidence was at a past date, not relative to now.
     *
     * @param asOf The point in time to calculate confidence for
     * @param k Decay rate multiplier (defaults to [DEFAULT_DECAY_K])
     * @return Effective confidence after decay as of the given time
     */
    @JvmOverloads
    fun effectiveConfidenceAt(asOf: Instant, k: Double = DEFAULT_DECAY_K): Double {
        val t = temporal
        // Explicit retraction zeroes the fact out in any mode.
        if (t?.invalidatedAt != null && !t.invalidatedAt.isAfter(asOf)) return 0.0

        // DATED — a known valid window ([TemporalMetadata.validFrom] set). Crisply in-
        // or out-of-window: a CLOSED window is permanently true about itself and never
        // decays; an OPEN-ENDED one ("since X, still?") keeps decaying from validFrom.
        val validFrom = t?.validFrom
        if (validFrom != null) {
            if (!t.isCurrentAsOf(asOf)) return 0.0
            if (t.validTo != null) return confidence
            return confidence * decayFactor(from = validFrom, to = asOf, k = k)
        }

        // DECAYING — no valid window: confidence fades from the last content revision (the decay
        // anchor), but using the fact refreshes it too — anchor on whichever is more recent, content
        // edit or access, so a used memory keeps earning its keep instead of fading purely from age.
        val anchor = maxOf(contentRevised, lastAccessed)
        return confidence * decayFactor(from = anchor, to = asOf, k = k)
    }

    private fun decayFactor(from: Instant, to: Instant, k: Double): Double {
        val ageInDays = java.time.Duration.between(from, to).toDays().toDouble()
            .coerceAtLeast(0.0)  // Don't apply negative decay for future dates
        return kotlin.math.exp(-decay * k * ageInDays)
    }

    /**
     * Create a copy with decay applied to confidence.
     * Useful for retrieval ranking where older propositions should be weighted less.
     *
     * @param k Decay rate multiplier (defaults to [DEFAULT_DECAY_K])
     * @return Proposition with decayed confidence
     */
    @JvmOverloads
    fun withDecayApplied(k: Double = DEFAULT_DECAY_K): Proposition {
        val effectiveConf = effectiveConfidence(k).coerceIn(0.0, 1.0)
        return copy(confidence = effectiveConf)
    }

    /**
     * Makes a draft that holds every value of this proposition, so Java code can change a few
     * of them and build a new proposition.
     *
     * A draft step sets one value and leaves the revision times as they are. To record a change
     * now, use the with methods on the proposition.
     *
     * @return a draft that builds a proposition equal to this one until a step changes it
     */
    fun toDraft(): PropositionDraft = PropositionDraft.from(this)
}
