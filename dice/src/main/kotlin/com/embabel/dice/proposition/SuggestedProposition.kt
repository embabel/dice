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
import com.embabel.common.core.types.ZeroToOne
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonPropertyDescription

/**
 * A mention suggested by the LLM during proposition extraction.
 * Lighter weight than EntityMention - contains only what the LLM provides.
 *
 * @property span The text as it appears in the proposition
 * @property type Entity type label from schema (e.g., "Person")
 * @property suggestedId Entity ID if the LLM can identify a specific entity
 * @property role The role of this mention in the proposition
 */
data class SuggestedMention(
    @param:JsonPropertyDescription("The text as it appears in the proposition (e.g., Jim). No quotes. Must be legal in a JSON string")
    val span: String,
    @param:JsonPropertyDescription("Suggested entity type from schema (e.g., 'Person', 'Technology')")
    val type: String,
    @param:JsonPropertyDescription("Entity ID if identifiable, null otherwise")
    val suggestedId: String? = null,
    @param:JsonPropertyDescription("Role: SUBJECT, OBJECT, or OTHER")
    val role: String = "OTHER",
) {
    /**
     * Convert to EntityMention with the resolved ID (if any).
     */
    fun toEntityMention(resolvedId: String? = suggestedId): EntityMention =
        EntityMention(
            span = span,
            type = type,
            resolvedId = resolvedId,
            role = parseRole(),
            hints = buildHints(),
        )

    private fun parseRole(): MentionRole = try {
        MentionRole.valueOf(role.uppercase())
    } catch (e: IllegalArgumentException) {
        MentionRole.OTHER
    }

    private fun buildHints(): Map<String, Any> = buildMap {
        suggestedId?.let { put("suggestedId", it) }
    }
}

/**
 * A proposition suggested by the LLM from chunk analysis.
 * This is the output type from the propose_facts prompt.
 *
 * @property text The factual statement in natural language
 * @property mentions Entities referenced in the statement
 * @property confidence LLM's certainty (0.0-1.0)
 * @property decay How quickly this information becomes stale (0.0-1.0)
 * @property importance How much this fact matters to remember (0.0-1.0)
 * @property reasoning LLM's explanation for extracting this
 * @property metadata What the extractor, not the model, records about where this came from, such as the
 *   turn of a conversation it was extracted from (see
 *   [com.embabel.dice.proposition.extraction.assembly.ExtractionUnit.provenance]). It becomes the
 *   [Proposition.metadata] of the proposition made from this. Never read from the model's answer, and not
 *   in the schema the model is given.
 * @property standing Where what it says stands, when the extraction asked (see [PropositionStanding]).
 *   Left out of the JSON schema and of what is read from a model's answer, so Dice's default prompt
 *   and answer are unchanged; an extraction format that asks for it sets it when it reads its answer.
 */
data class SuggestedProposition(
    @param:JsonPropertyDescription("The factual statement in natural language (e.g., 'Jim is an expert in GOAP')")
    val text: String,
    @param:JsonPropertyDescription("Entities mentioned in this statement. Don't include if you're not sure of any.")
    val mentions: List<SuggestedMention> = emptyList(),
    @param:JsonPropertyDescription("Certainty of this fact (0.0-1.0)")
    override val confidence: ZeroToOne,
    @param:JsonPropertyDescription("How quickly this becomes stale (0.0=permanent, 1.0=very temporary)")
    override val decay: ZeroToOne = 0.0,
    @param:JsonPropertyDescription("How much this fact matters to remember (0.0=trivial, 1.0=critical). Independent of confidence.")
    override val importance: ZeroToOne = 0.5,
    @param:JsonPropertyDescription("Explanation for why this was extracted")
    val reasoning: String = "",
    // Default-empty for back-compat: existing callers build a
    // SuggestedProposition before grounding is known; conversion
    // to Proposition takes grounding as a parameter (see `toProposition`).
    override val grounding: List<String> = emptyList(),
    // Default `"propose_facts"` keeps the existing LLM-extraction call
    // sites — the sole producer of SuggestedProposition today —
    // source-tagged without code changes elsewhere.
    override val source: String = "propose_facts",
    @field:JsonIgnore
    @get:JsonIgnore
    val metadata: Map<String, Any> = emptyMap(),
    @field:JsonIgnore
    @get:JsonIgnore
    val standing: PropositionStanding? = null,
) : Suggestion {

    /** The constructor as it was before [metadata] and [standing], kept so code compiled against it still links. */
    constructor(
        text: String,
        mentions: List<SuggestedMention>,
        confidence: ZeroToOne,
        decay: ZeroToOne,
        importance: ZeroToOne,
        reasoning: String,
        grounding: List<String>,
        source: String,
    ) : this(text, mentions, confidence, decay, importance, reasoning, grounding, source, emptyMap(), null)

    /** The constructor as it was before [standing], kept so code compiled against it still links. */
    constructor(
        text: String,
        mentions: List<SuggestedMention>,
        confidence: ZeroToOne,
        decay: ZeroToOne,
        importance: ZeroToOne,
        reasoning: String,
        grounding: List<String>,
        source: String,
        metadata: Map<String, Any>,
    ) : this(text, mentions, confidence, decay, importance, reasoning, grounding, source, metadata, null)

    /**
     * Convert to a Proposition with the given chunk grounding.
     * Entity resolution happens separately.
     */
    fun toProposition(chunkIds: List<String>, contextId: ContextId): Proposition =
        Proposition(
            contextId = contextId,
            text = text,
            mentions = mentions.map { it.toEntityMention() },
            confidence = confidence.coerceIn(0.0, 1.0),
            decay = decay.coerceIn(0.0, 1.0),
            importance = importance.coerceIn(0.0, 1.0),
            reasoning = reasoning.ifBlank { null },
            grounding = chunkIds,
            metadata = metadata,
            standing = standing,
        )
}

/**
 * Container for propositions suggested from a single chunk.
 */
data class SuggestedPropositions(
    val chunkId: String,
    val propositions: List<SuggestedProposition>,
)
