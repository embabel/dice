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
import com.embabel.common.textio.template.JinjavaTemplateRenderer
import com.embabel.common.textio.template.TemplateRenderer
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
import java.util.concurrent.atomic.AtomicBoolean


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
    private val template: String = "dice/extract_propositions",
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

    // An app whose templates the prompt check cannot load would hit the same failure on
    // every labelled window, so only the first one is a warning.
    private val promptCheckFailureWarned = AtomicBoolean(false)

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
        // Our own values go in after the caller's, so a caller variable of the same name
        // cannot switch the item instructions off, or swap in other text, while the
        // extractor still maps item labels. On an ordinary chunk a caller may still
        // supply its own model, as before.
        val variables = if (windowItems.isNotEmpty()) {
            context.promptVariables + mapOf("model" to templateModel, "labelledWindow" to true)
        } else {
            mapOf("model" to templateModel) + context.promptVariables + ("labelledWindow" to false)
        }
        // A custom template can still drop the item instructions, so labels are only
        // mapped when the prompt the model sees really asked for them.
        val items = if (windowItems.isNotEmpty() && promptAsksForItemLabels(variables)) windowItems else emptyList()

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

        return SuggestedPropositions(
            chunkId = chunk.id,
            propositions = result.propositions.map { it.copy(grounding = itemGroundingIds(it.grounding, items)) },
        )
    }

    /**
     * Renders the template with the same variables the model call gets and checks that the
     * item label instruction from `existing_propositions.jinja` is in it.
     *
     * The model call renders through the platform's own renderer, which we cannot see, so this
     * renders a copy with the default Jinja setup (templates under `classpath:/prompts/`). If that
     * copy cannot be rendered, for example because the platform resolves templates somewhere
     * else, the answer is no: whole-window grounding is the safe choice when we cannot tell.
     *
     * @param variables The template variables sent with the model call.
     * @return true when the rendered prompt contains the item label instruction.
     */
    private fun promptAsksForItemLabels(variables: Map<String, Any>): Boolean {
        val prompt = try {
            promptCheckRenderer.renderLoadedTemplate(template, variables)
        } catch (e: Exception) {
            val message =
                "Could not render template {} to check for item label instructions, so item labels will not be mapped: {}"
            if (promptCheckFailureWarned.compareAndSet(false, true)) {
                logger.warn(message, template, e.message)
            } else {
                logger.debug(message, template, e.message)
            }
            return false
        }
        if (ITEM_LABEL_INSTRUCTION in prompt) return true
        logger.warn(
            "Template {} did not include the item label instructions for a labelled window, so item labels will not be mapped",
            template,
        )
        return false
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
     * @return The grounding ids of the matched items in the order first named.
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
            .map { items[it].id }
            .toList()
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

            // A suggestion from a labelled window arrives with item grounding ids, which are UUIDs.
            // Anything else, such as a raw item label the model wrote, falls back to the chunk id.
            // Jackson can leave a null in the list, so each value is checked before parsing.
            @Suppress("UNCHECKED_CAST")
            val grounding = suggested.grounding as List<String?>
            val chunkIds = if (grounding.isNotEmpty() && grounding.all { it != null && WindowItems.isUuid(it) }) suggested.grounding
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
 * The sentence `existing_propositions.jinja` writes for a labelled window, telling the model to
 * put item numbers in `grounding`. If a rendered prompt lacks it, the model was never asked for
 * item numbers, so any it returns are not trusted.
 */
private const val ITEM_LABEL_INSTRUCTION =
    "For each statement, put in `grounding` the numbers of the items it was drawn from."

/** Renders a copy of the extraction prompt so the extractor can check what was asked. */
private val promptCheckRenderer: TemplateRenderer by lazy { JinjavaTemplateRenderer() }

/**
 * Class for parsing LLM output.
 */
data class PropositionsResult(
    val propositions: List<SuggestedProposition>,
)
