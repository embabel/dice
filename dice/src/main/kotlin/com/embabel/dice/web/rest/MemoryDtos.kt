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
package com.embabel.dice.web.rest

import com.embabel.dice.common.SchemaAdherence
import com.embabel.dice.proposition.EntityMention
import com.embabel.dice.proposition.MentionRole
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.PropositionStanding
import com.embabel.dice.proposition.PropositionStatus
import com.embabel.dice.proposition.revision.RevisionResult
import com.embabel.dice.provenance.ProvenanceEntry
import com.fasterxml.jackson.annotation.JsonInclude
import org.jetbrains.annotations.ApiStatus
import java.time.Instant

// ============================================================================
// Request DTOs
// ============================================================================

/**
 * Request to extract propositions from text.
 * @param text The text to extract propositions from
 * @param sourceId Optional source identifier for provenance
 * @param knownEntities Entities to associate with extracted propositions (e.g., the user)
 * @param schemaName Optional schema name for extraction. Uses default if not specified.
 * @param options Extraction options
 * @param sourceLocator Optional typed pointer to where this text came from
 * @param sourceRevision Optional opaque revision of [sourceLocator]. Requires [sourceLocator];
 * the controller rejects a revision on its own, because there would be nothing to attach it to.
 */
data class ExtractRequest @JvmOverloads constructor(
    val text: String,
    val sourceId: String? = null,
    val knownEntities: List<KnownEntityDto> = emptyList(),
    val schemaName: String? = null,
    val options: ExtractOptions = ExtractOptions(),
    val sourceLocator: SourceLocatorInputDto? = null,
    val sourceRevision: String? = null,
)

/**
 * A source locator on the wire. [kind] picks which of the four locator types to build and
 * decides what the other fields mean: `connector` is the only kind that takes a [connectorId],
 * and the other three reject it rather than ignore it.
 *
 * @param kind one of `uri`, `file`, `content`, `connector`
 * @param value the locator's own identifier — the URI, path, content hash, or external id
 * @param connectorId the connecting system's id, for `connector` locators only
 * @param display an optional human-readable label
 */
@ApiStatus.Experimental
data class SourceLocatorInputDto(
    val kind: String,
    val value: String,
    val connectorId: String? = null,
    val display: String? = null,
)

data class ExtractOptions(
    val schemaAdherence: SchemaAdherenceDto = SchemaAdherenceDto.DEFAULT,
)

enum class SchemaAdherenceDto {
    STRICT, DEFAULT, RELAXED;

    fun toSchemaAdherence(): SchemaAdherence = when (this) {
        STRICT -> SchemaAdherence.STRICT
        DEFAULT -> SchemaAdherence.DEFAULT
        RELAXED -> SchemaAdherence.RELAXED
    }
}

data class KnownEntityDto(
    val id: String,
    val name: String,
    val type: String,
    val description: String? = null,
    val role: String = "A referenced entity",
)

/**
 * Request to search memory by similarity.
 */
data class MemorySearchRequest(
    val query: String,
    val topK: Int = 10,
    val similarityThreshold: Double = 0.7,
    val filters: MemorySearchFilters = MemorySearchFilters(),
)

data class MemorySearchFilters(
    val status: List<PropositionStatus>? = null,
    val mentionTypes: List<String>? = null,
    val minConfidence: Double? = null,
)

/**
 * Request to create a proposition directly.
 */
data class CreatePropositionRequest(
    val text: String,
    val mentions: List<MentionDto> = emptyList(),
    val confidence: Double = 0.9,
    val decay: Double = 0.0,
    val reasoning: String? = null,
    /** Where what it says stands, as one of the controller's standing words ("proposed"), or null when unsaid. */
    val standing: String? = null,
)

data class MentionDto(
    val name: String,
    val type: String,
    val suggestedId: String? = null,
    val role: String = "OTHER",
) {
    fun toEntityMention(resolvedId: String? = suggestedId): EntityMention = EntityMention(
        span = name,
        type = type,
        resolvedId = resolvedId,
        role = try { MentionRole.valueOf(role.uppercase()) } catch (e: Exception) { MentionRole.OTHER },
    )
}

// ============================================================================
// Response DTOs
// ============================================================================

/**
 * Response from extraction endpoint.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
data class ExtractResponse(
    val chunkId: String,
    val contextId: String,
    val propositions: List<PropositionDto>,
    val entities: EntitySummary,
    val revision: RevisionSummary?,
)

/**
 * Body of a 400 from the extraction endpoints.
 *
 * @property error the reason the request was refused, in the words of the check that refused it.
 *   A length rejection names the [com.embabel.dice.provenance.SourceIdentityBounds] limit it broke
 *   and the length that broke it, so a caller can see what to stay under.
 */
@ApiStatus.Experimental
data class ExtractErrorResponse(
    val error: String,
)

/**
 * Response from file extraction endpoint.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
data class FileExtractResponse(
    val sourceId: String,
    val contextId: String,
    val filename: String,
    val chunksProcessed: Int,
    val totalPropositions: Int,
    val chunks: List<ChunkSummary>,
    val entities: EntitySummary,
    val revision: RevisionSummary?,
)

/**
 * Summary of a processed chunk.
 */
data class ChunkSummary(
    val chunkId: String,
    val propositionCount: Int,
    val preview: String,
)

data class EntitySummary(
    val created: List<String>,
    val resolved: List<String>,
    val failed: List<String>,
)

data class RevisionSummary(
    val created: Int,
    val merged: Int,
    val reinforced: Int,
    val contradicted: Int,
    val generalized: Int,
)

/**
 * Proposition DTO for API responses.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
data class PropositionDto(
    val id: String,
    val contextId: String,
    val text: String,
    val mentions: List<EntityMentionDto>,
    val confidence: Double,
    val decay: Double,
    val reasoning: String?,
    val grounding: List<String>,
    val provenance: List<ProvenanceEntryDto>,
    val created: Instant,
    val revised: Instant,
    val lastAccessed: Instant,
    val status: PropositionStatus,
    val action: String? = null,
    /** Where what it says stands; left out of the JSON when unsaid. */
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val standing: PropositionStanding? = null,
) {
    companion object {
        fun from(proposition: Proposition, action: String? = null): PropositionDto = PropositionDto(
            id = proposition.id,
            contextId = proposition.contextIdValue,
            text = proposition.text,
            mentions = proposition.mentions.map { EntityMentionDto.from(it) },
            confidence = proposition.confidence,
            decay = proposition.decay,
            reasoning = proposition.reasoning,
            grounding = proposition.grounding,
            provenance = proposition.provenanceEntries.map { ProvenanceEntryDto.from(it) },
            created = proposition.created,
            revised = proposition.revised,
            lastAccessed = proposition.lastAccessed,
            status = proposition.status,
            action = action,
            standing = proposition.standing,
        )

        fun from(proposition: Proposition, revisionResult: RevisionResult): PropositionDto =
            from(proposition, revisionResult.toAction())
    }
}

@JsonInclude(JsonInclude.Include.NON_NULL)
data class EntityMentionDto(
    val name: String,
    val type: String,
    val resolvedId: String?,
    val role: String,
) {
    companion object {
        fun from(mention: EntityMention): EntityMentionDto = EntityMentionDto(
            name = mention.span,
            type = mention.type,
            resolvedId = mention.resolvedId,
            role = mention.role.name,
        )
    }
}

/**
 * Slim view of where a proposition came from — one source reference per entry.
 *
 * @property locator stable key of the source reference (e.g. `content:<hash>`, `uri:...`,
 *   `connector:gmail:<id>`); see [com.embabel.dice.provenance.SourceLocator.key]
 * @property display optional human-readable label for the source
 * @property chunkId the chunk this proposition was extracted from, when known
 * @property startOffset character offset where the supporting span begins, when known
 * @property endOffset character offset where the supporting span ends, when known
 * @property contentHash hash of the source content, when known
 * @property sourceRevision the provider's opaque revision of this source, when known. Absent
 *   from the JSON when null, so a revisionless entry serializes exactly as it always did.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
data class ProvenanceEntryDto @JvmOverloads constructor(
    val locator: String,
    val display: String?,
    val chunkId: String?,
    val startOffset: Int?,
    val endOffset: Int?,
    val contentHash: String?,
    val sourceRevision: String? = null,
) {
    companion object {
        fun from(entry: ProvenanceEntry): ProvenanceEntryDto = ProvenanceEntryDto(
            locator = entry.locator.key(),
            display = entry.locator.display,
            chunkId = entry.chunkId,
            startOffset = entry.startOffset,
            endOffset = entry.endOffset,
            contentHash = entry.contentHash,
            sourceRevision = entry.sourceRevision,
        )
    }
}

/**
 * Response for memory retrieval.
 */
data class MemoryResponse(
    val contextId: String,
    val count: Int,
    val propositions: List<PropositionDto>,
)

/**
 * Response for memory search.
 */
data class MemorySearchResponse(
    val contextId: String,
    val query: String,
    val results: List<SimilarityResultDto>,
)

data class SimilarityResultDto(
    val proposition: PropositionDto,
    val score: Double,
)

/**
 * Response for memory by entity.
 */
data class EntityMemoryResponse(
    val entity: EntityReference,
    val propositions: List<PropositionDto>,
)

data class EntityReference(
    val id: String,
    val type: String,
    val name: String?,
)

/**
 * Response for delete operation.
 */
data class DeleteResponse(
    val id: String,
    val status: PropositionStatus,
    val previousStatus: PropositionStatus?,
)

// ============================================================================
// Helpers
// ============================================================================

private fun RevisionResult.toAction(): String = when (this) {
    is RevisionResult.New -> "CREATED"
    is RevisionResult.Merged -> "MERGED"
    is RevisionResult.Reinforced -> "REINFORCED"
    is RevisionResult.Contradicted -> "CONTRADICTED"
    is RevisionResult.Generalized -> "GENERALIZED"
}
