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
package com.embabel.dice.proposition.extraction

import com.embabel.agent.api.common.Ai
import com.embabel.agent.api.common.CreationExample
import com.embabel.agent.rag.model.Chunk
import com.embabel.common.ai.model.LlmOptions
import com.embabel.dice.common.Resolutions
import com.embabel.dice.common.SchemaAdherence
import com.embabel.dice.common.SourceAnalysisContext
import com.embabel.dice.common.SuggestedEntities
import com.embabel.dice.common.SuggestedEntity
import com.embabel.dice.common.SuggestedEntityResolution
import com.embabel.dice.common.filter.MentionFilter
import com.embabel.dice.common.filter.checkedVerdicts
import com.embabel.dice.common.validation.ValidationResult
import com.embabel.dice.incremental.WindowItem
import com.embabel.dice.incremental.WindowItems
import com.embabel.dice.proposition.MentionKey
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.PropositionExtractor
import com.embabel.dice.proposition.PropositionRepository
import com.embabel.dice.proposition.PropositionStatus
import com.embabel.dice.proposition.SuggestedMention
import com.embabel.dice.proposition.SuggestedProposition
import com.embabel.dice.proposition.SuggestedPropositions
import org.slf4j.LoggerFactory
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap


/**
 * Controls whose perspective propositions are extracted from in conversational text.
 *
 * When the input contains dialogue between a user and an assistant, this determines
 * which speaker's facts are prioritized.
 */
enum class ExtractionPerspective(val description: String) {

    /** Extract facts from all speakers (default, backward compatible) */
    ALL("Extract facts stated by any speaker in the text."),

    /** Extract facts stated by or about the user; ignore assistant self-descriptions */
    USER("Extract facts SOLELY from the user's messages. Do NOT extract facts that originate only from assistant or system messages. Always attribute facts to the user using their name as an entity mention."),

    /** Extract facts stated by or about the assistant — what it decided, expressed, or revealed about itself */
    AGENT("Extract facts about the assistant's own knowledge, decisions, and expressed opinions. Focus on what the assistant said, decided, or revealed about itself. Do NOT extract facts about the user unless the assistant is referencing them."),

    /**
     * Everything [ALL] extracts, PLUS relationships a non-user entity explicitly
     * states about itself or another non-user entity, using whatever relationship
     * types the extraction schema already declares. Opt-in; the default stays [ALL].
     * Lets a consumer mine e.g. a correspondent's own employer from their signature —
     * facts the user-centric default guidance otherwise suppresses because the user is
     * not a participant.
     *
     * This stays a *value of the existing perspective enum* deliberately: it composes
     * with neither [USER] nor [AGENT] (a single call has one perspective). The day a
     * consumer needs "non-user relationships" AND a user/agent lens at the same time,
     * that is the signal to promote it to its own orthogonal setting rather than adding
     * more enum values here.
     */
    NON_USER_RELATIONSHIPS(
        """
        Extract facts stated by any speaker in the text. ADDITIONALLY, when the text
        explicitly states a relationship between two non-user entities that matches
        one of the relationship types defined in the schema (for example a
        correspondent's own employer drawn from their message body or email
        signature) — extract it as a proposition and emit BOTH the SUBJECT and
        OBJECT mentions, even when the workspace user is not a participant in that
        relationship. Key a person by their NAME, never by an email address.
        """.trimIndent().replace("\n", " "),
    ),
}

interface ExtractionConfig {
    val schemaAdherence: SchemaAdherence

    /**
     * Backward compatibility: returns true if entities should be locked to schema.
     */
    val lockToSchema: Boolean
        get() = schemaAdherence.entities
}

/**
 * Model passed to the Jinja template for proposition extraction.
 */
data class TemplateModel(
    val context: SourceAnalysisContext,
    val chunk: Chunk,
    override val schemaAdherence: SchemaAdherence,
    val existingPropositions: List<Proposition>,
    val perspective: ExtractionPerspective = ExtractionPerspective.ALL,
) : ExtractionConfig

/**
 * LLM-based proposition extractor.
 * Uses a Jinja template to extract propositions from chunks.
 *
 * ## Custom Templates
 *
 * Custom templates can include the default template and add domain-specific focus:
 *
 * ```jinja
 * {% include "dice/extract_propositions.jinja" %}
 *
 * FOCUS:
 *
 * Extract facts about the user and the user's musical preferences:
 *
 * - The user's level of knowledge about music theory
 * - Favorite genres, artists, and songs
 * - Instruments they play or want to learn
 * - Listening habits and contexts
 * ...
 * ```
 *
 * @param llmOptions LLM configuration
 * @param ai AI service for LLM calls
 * @param template Template name for proposition extraction. Unless
 * the TemplateResolver in use has been customized, this will be the path to a Jinja template
 * under /src/main/resources/prompts.
 * The templates should expect an object of type [TemplateModel] as input with name "model".
 * The default is "dice/extract_propositions". Users can override this
 * or use it as an example for a custom template.
 * Item numbers on a labelled window are only mapped to items with the default template. A custom
 * template, even one that includes the default, gets statements grounded on the whole chunk.
 * @param examples Optional list of examples for few-shot prompting.
 * @param schemaAdherence Configuration for how strictly to adhere to the schema for entities and predicates.
 * @param existingPropositionsToShow Number of existing propositions to show in the prompt.
 * @param propositionRepository Optional repository to fetch existing propositions from.
 * When provided, existing propositions for the context will be included in the prompt
 * to help the LLM avoid duplicates and maintain consistency.
 * @param perspective Controls whose perspective propositions are extracted from. See [ExtractionPerspective].
 */
data class LlmPropositionExtractor(
    private val llmOptions: LlmOptions,
    private val ai: Ai,
    private val template: String = DEFAULT_TEMPLATE,
    private val examples: List<CreationExample<PropositionsResult>> = emptyList(),
    override val schemaAdherence: SchemaAdherence = SchemaAdherence.DEFAULT,
    val existingPropositionsToShow: Int = 100,
    private val propositionRepository: PropositionRepository? = null,
    val perspective: ExtractionPerspective = ExtractionPerspective.ALL,
) : PropositionExtractor, ExtractionConfig {

    companion object {

        @JvmStatic
        fun withLlm(
            llm: LlmOptions,
        ): Builder {
            return Builder(llm)
        }

        /**
         * Start building an extractor that uses the given model options.
         *
         * @param llm the model options the extractor sends with each call
         * @return a builder that becomes an extractor once an AI service is given
         */
        @JvmStatic
        fun builder(llm: LlmOptions): LlmPropositionExtractorBuilder = LlmPropositionExtractorBuilder(llm)

        class Builder(
            private val llmOptions: LlmOptions,
        ) {

            fun withAi(ai: Ai): LlmPropositionExtractor =
                LlmPropositionExtractorBuilder(llmOptions).withAi(ai)
        }
    }

    private val logger = LoggerFactory.getLogger(LlmPropositionExtractor::class.java)

    // The grounding lists extract built from item labels. Resolution keeps item ids only when
    // they arrive in one of these lists, in the context they were mapped in.
    private val mappedGroundings = MappedGroundings()

    /**
     * Set the number of existing propositions to show in prompts.
     */
    fun withExistingPropositionsToShow(
        count: Int
    ): LlmPropositionExtractor {
        return this.copy(
            existingPropositionsToShow = count,
        )
    }

    fun withExample(example: CreationExample<PropositionsResult>): LlmPropositionExtractor {
        return this.copy(
            examples = this.examples + example,
        )
    }

    fun withExamples(
        examples: List<CreationExample<PropositionsResult>>
    ): LlmPropositionExtractor {
        return this.copy(
            examples = this.examples + examples,
        )
    }

    fun withTemplate(templateName: String): LlmPropositionExtractor {
        return this.copy(
            template = templateName,
        )
    }

    /**
     * Set the schema adherence configuration.
     */
    fun withSchemaAdherence(adherence: SchemaAdherence): LlmPropositionExtractor {
        return this.copy(
            schemaAdherence = adherence,
        )
    }

    /**
     * Set the proposition repository to fetch existing propositions from.
     * When provided, existing propositions for the context will be included in the prompt.
     */
    fun withPropositionRepository(repository: PropositionRepository): LlmPropositionExtractor {
        return this.copy(
            propositionRepository = repository,
        )
    }

    /**
     * Set the extraction perspective. Controls whose facts are extracted
     * from conversational text. See [ExtractionPerspective].
     */
    fun withPerspective(perspective: ExtractionPerspective): LlmPropositionExtractor {
        return this.copy(
            perspective = perspective,
        )
    }

    private fun extractExistingPropositions(context: SourceAnalysisContext): List<Proposition> {
        if (propositionRepository == null) {
            return emptyList()
        }

        val existing = propositionRepository.findByContextId(context.contextId)
            .filter { it.status == PropositionStatus.ACTIVE }
            .sortedByDescending { it.confidence }
            .take(existingPropositionsToShow)

        if (existing.isNotEmpty()) {
            logger.debug(
                "Found {} existing propositions for context {} (showing top {})",
                propositionRepository.findByContextId(context.contextId).size,
                context.contextId,
                existing.size
            )
        }

        return existing
    }

    override fun extract(
        chunk: Chunk,
        context: SourceAnalysisContext,
    ): SuggestedPropositions {
        logger.debug("Extracting propositions from chunk {}", chunk.id)

        val existingPropositions = extractExistingPropositions(context)
        val windowItems = WindowItems.of(chunk, context.contextId.value)
        val templateModel = TemplateModel(
            context = context,
            chunk = chunk,
            schemaAdherence = schemaAdherence,
            existingPropositions = existingPropositions,
            // A per-call perspective on the context overrides this
            // extractor's instance default; otherwise unchanged.
            perspective = context.perspective ?: perspective,
        )
        // Only the default template is known to ask the model for item numbers. A custom
        // template may drop that instruction, and we cannot see what it renders, so it gets
        // exactly the variables it got before item grounding existed, and its windows are
        // grounded on the whole chunk.
        val usesDefaultTemplate = template == DEFAULT_TEMPLATE
        val variables = when {
            !usesDefaultTemplate -> mapOf("model" to templateModel) + context.promptVariables
            // Our own values go in after the caller's, so a caller variable of the same name
            // cannot switch the item instructions off, or swap in other text, while the
            // extractor still maps item labels.
            windowItems.isNotEmpty() ->
                context.promptVariables + mapOf("model" to templateModel, "labelledWindow" to true)
            // On an ordinary chunk a caller may still supply its own model, as before.
            else -> mapOf("model" to templateModel) + context.promptVariables + ("labelledWindow" to false)
        }
        val items = if (usesDefaultTemplate) windowItems else emptyList()

        val result = ai
            .withLlm(llmOptions)
            .withId("extract-propositions")
            .creating(PropositionsResult::class.java)
            .withExamples(examples)
            .fromTemplate(
                templateName = template,
                model = variables,
            )

        logger.debug("Extracted {} propositions from chunk {}", result.propositions.size, chunk.id)

        val contextId = context.contextId.value
        return SuggestedPropositions(
            chunkId = chunk.id,
            propositions = result.propositions.map {
                val grounding = itemGroundingIds(it.grounding, items)
                if (grounding.isNotEmpty()) mappedGroundings.remember(grounding, contextId)
                it.copy(grounding = grounding)
            },
        )
    }

    /**
     * Maps the item numbers the model wrote in a statement's grounding to the grounding ids of
     * those items, or returns an empty list when the chunk has no items or no number matches.
     *
     * A value counts only when, once trimmed, it equals one of the label numbers `"1"` to `"n"`
     * exactly, so text such as `"01"`, `"+2"` or an echoed id is ignored. Repeated numbers keep
     * the first one seen. Null values from a malformed reply are skipped.
     *
     * @param numbers The values the model put in the statement's grounding.
     * @param items The window's items in label order, empty for a chunk that is not a window.
     * @return The grounding ids of the matched items in the order first named, as a new list
     * each time, since resolution recognises the list itself.
     */
    private fun itemGroundingIds(numbers: List<String>, items: List<WindowItem>): List<String> {
        if (items.isEmpty()) return emptyList()
        val labels = (1..items.size).map { it.toString() }
        @Suppress("UNCHECKED_CAST")
        return (numbers as List<String?>).asSequence()
            .filterNotNull()
            .map { it.trim() }
            .map { labels.indexOf(it) }
            .filter { it >= 0 }
            .distinct()
            .mapTo(ArrayList()) { items[it].id }
    }

    override fun toSuggestedEntities(
        suggestedPropositions: SuggestedPropositions,
        context: SourceAnalysisContext,
        sourceText: String?,
        mentionFilter: MentionFilter?,
    ): SuggestedEntities {
        // Collect all unique mentions across all propositions
        val uniqueMentions = mutableMapOf<MentionKey, SuggestedMention>()

        for (proposition in suggestedPropositions.propositions) {
            val verdicts = if (mentionFilter == null || proposition.mentions.isEmpty()) {
                null
            } else {
                mentionFilter.checkedVerdicts(proposition, context)
            }

            for ((index, mention) in proposition.mentions.withIndex()) {
                val verdict = verdicts?.get(index)
                if (verdict is ValidationResult.Invalid) {
                    logger.debug("Filtered mention '{}': {}", mention.span, verdict.reason)
                    continue
                }

                val key = MentionKey.from(mention)
                // Keep the first occurrence (or one with suggestedId if available)
                val existing = uniqueMentions[key]
                if (existing == null || (existing.suggestedId == null && mention.suggestedId != null)) {
                    uniqueMentions[key] = mention
                }
            }
        }

        val suggestedEntities = uniqueMentions.values.map {
            SuggestedEntity(
                labels = listOf(it.type),
                name = it.span,
                summary = "Entity mentioned in proposition",
                id = it.suggestedId,
                properties = emptyMap(),
                chunkId = suggestedPropositions.chunkId,
            )
        }

        logger.debug(
            "Converted {} propositions to {} unique suggested entities",
            suggestedPropositions.propositions.size,
            suggestedEntities.size
        )

        return SuggestedEntities(
            suggestedEntities = suggestedEntities,
            sourceText = sourceText,
        )
    }

    override fun resolvePropositions(
        suggestedPropositions: SuggestedPropositions,
        resolutions: Resolutions<SuggestedEntityResolution>,
        context: SourceAnalysisContext,
    ): List<Proposition> {
        // Build a map from mention key to resolved entity ID
        val resolutionMap = buildResolutionMap(resolutions)

        logger.debug("Resolution map has {} entries", resolutionMap.size)

        return suggestedPropositions.propositions.map { suggested ->
            val resolvedMentions = suggested.mentions.map { mention ->
                val key = MentionKey.from(mention)
                val resolvedId = resolutionMap[key]
                mention.toEntityMention(resolvedId)
            }

            // Item ids are kept only when extract mapped them for this suggestion in this context.
            // Anything else, such as ids from another context, a raw label the model wrote, or a
            // grounding some other extractor wrote, falls back to the chunk id, as it always did.
            val chunkIds = if (mappedGroundings.isMapped(suggested.grounding, context.contextId.value)) suggested.grounding.toList()
            else listOf(suggestedPropositions.chunkId)
            suggested.toProposition(chunkIds = chunkIds, contextId = context.contextId)
                .copy(mentions = resolvedMentions)
        }
    }

    private fun buildResolutionMap(
        resolutions: Resolutions<SuggestedEntityResolution>
    ): Map<MentionKey, String> {
        val map = mutableMapOf<MentionKey, String>()

        for (resolution in resolutions.resolutions) {
            val recommended = resolution.recommended ?: continue
            val suggested = resolution.suggested

            // The suggested entity's name and first label give the mention key.
            val key = MentionKey.of(suggested.name, suggested.labels.firstOrNull() ?: continue)
            map[key] = recommended.id
        }

        return map
    }

}

/**
 * Remembers which grounding lists the extractor built from item labels, and in which context.
 *
 * Entries are keyed by the list object itself rather than its contents, so a list of the same ids
 * written by anyone else is not mistaken for one the extractor mapped. A copy of a suggestion keeps
 * the same list, so the pipeline dropping a mention does not lose the item ids. Keys are held
 * weakly and cleared entries are swept on each call, so nothing outlives the suggestions it is
 * about. Safe to call from several threads at once.
 */
private class MappedGroundings {

    /** A weak key that compares by the identity of the list it points at. */
    private class Key(list: List<String>, queue: ReferenceQueue<List<String>>?) : WeakReference<List<String>>(list, queue) {
        private val hash = System.identityHashCode(list)

        override fun hashCode(): Int = hash

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Key) return false
            val list = get()
            return list != null && list === other.get()
        }
    }

    /** The context a list was mapped in, and a copy of its ids in case someone changes the list later. */
    private data class Mapping(val contextId: String, val ids: List<String>)

    private val cleared = ReferenceQueue<List<String>>()
    private val mappings = ConcurrentHashMap<Key, Mapping>()

    fun remember(grounding: List<String>, contextId: String) {
        sweep()
        mappings[Key(grounding, cleared)] = Mapping(contextId, grounding.toList())
    }

    /** Whether [grounding] is a list this extractor mapped in [contextId], still holding the ids it mapped. */
    fun isMapped(grounding: List<String>, contextId: String): Boolean {
        sweep()
        if (grounding.isEmpty()) return false
        val mapping = mappings[Key(grounding, null)] ?: return false
        return mapping.contextId == contextId && mapping.ids == grounding
    }

    private fun sweep() {
        while (true) {
            val key = cleared.poll() ?: return
            mappings.remove(key)
        }
    }
}

/** The built-in extraction template, the only one trusted to ask for item numbers. */
private const val DEFAULT_TEMPLATE = "dice/extract_propositions"

/**
 * Class for parsing LLM output.
 */
data class PropositionsResult(
    val propositions: List<SuggestedProposition>,
)
