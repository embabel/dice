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
import com.embabel.dice.proposition.MentionKey
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.PropositionExtractor
import com.embabel.dice.proposition.PropositionRepository
import com.embabel.dice.proposition.PropositionStatus
import com.embabel.dice.proposition.SuggestedMention
import com.embabel.dice.proposition.StandingVocabulary
import com.embabel.dice.proposition.SuggestedProposition
import com.embabel.dice.proposition.SuggestedPropositions
import com.embabel.dice.proposition.extraction.assembly.DroppedPropositionListener
import com.embabel.dice.proposition.extraction.assembly.ExtractionAssembly
import com.embabel.dice.proposition.extraction.assembly.ExtractionFormat
import com.embabel.dice.proposition.extraction.assembly.ExtractionUnit
import com.embabel.dice.proposition.extraction.assembly.PropositionVerdict
import org.jetbrains.annotations.ApiStatus
import org.slf4j.LoggerFactory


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
 *
 * @property context the context of the extraction
 * @property chunk the chunk being extracted, whole
 * @property schemaAdherence how strictly to keep to the schema
 * @property existingPropositions propositions already known for the context, to avoid repeating them
 * @property perspective whose facts are extracted
 * @property unit the part of [chunk] this call asks about; the whole chunk under the default assembly.
 *   Null only when a caller builds the model itself.
 * @property language the language the propositions are to be written in, or null when the extraction
 *   assembly leaves it to the template (the default prompt asks for English)
 * @property standings the standing words the format asks for, or null when it asks for none
 *   ([ExtractionFormat.standings])
 */
data class TemplateModel(
    val context: SourceAnalysisContext,
    val chunk: Chunk,
    override val schemaAdherence: SchemaAdherence,
    val existingPropositions: List<Proposition>,
    val perspective: ExtractionPerspective = ExtractionPerspective.ALL,
    val unit: ExtractionUnit? = null,
    val language: String? = null,
    @get:ApiStatus.Experimental
    val standings: StandingVocabulary? = null,
) : ExtractionConfig {

    /** The constructor as it was before extraction assemblies, kept so code compiled against it still links. */
    constructor(
        context: SourceAnalysisContext,
        chunk: Chunk,
        schemaAdherence: SchemaAdherence,
        existingPropositions: List<Proposition>,
        perspective: ExtractionPerspective,
    ) : this(context, chunk, schemaAdherence, existingPropositions, perspective, unit = null, language = null)

    /**
     * The [perspective]'s instruction when it narrows whose facts are extracted, or null for
     * [ExtractionPerspective.ALL], for a short prompt that only says it when it matters.
     */
    val speakerFocus: String?
        get() = perspective.takeIf { it != ExtractionPerspective.ALL }?.description

    /**
     * The standing words to choose from, as a prompt lists them ("ASKED, PROPOSED … or FACT"), or null
     * when the format asks for none.
     */
    @get:ApiStatus.Experimental
    val standingChoices: String?
        get() = standings?.names?.let { names ->
            if (names.size == 1) names.single() else names.dropLast(1).joinToString(", ") + " or " + names.last()
        }

    /**
     * Each standing word with what it means (its description, else its stage), for a prompt that asks for
     * an application's own words; empty for mail's ([StandingVocabulary.DEFAULT]), whose prompt says
     * what they mean in its own words, and when the format asks for none.
     */
    @get:ApiStatus.Experimental
    val standingMeanings: List<String>
        get() = standings?.takeIf { it != StandingVocabulary.DEFAULT }?.standings
            ?.map { "${it.name}: ${it.description ?: it.stage.word}" }
            .orEmpty()
}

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
 * The default, null, uses the template of the [assembly]'s format: "dice/extract_propositions"
 * under the default assembly. Users can override this or use it as an example for a custom template.
 * @param examples Optional list of examples for few-shot prompting.
 * @param schemaAdherence Configuration for how strictly to adhere to the schema for entities and predicates.
 * @param existingPropositionsToShow Number of existing propositions to show in the prompt.
 * @param propositionRepository Optional repository to fetch existing propositions from.
 * When provided, existing propositions for the context will be included in the prompt
 * to help the LLM avoid duplicates and maintain consistency.
 * @param perspective Controls whose perspective propositions are extracted from. See [ExtractionPerspective].
 * @param assembly The strategies extraction is assembled from: how a chunk is split into calls, the
 * prompt, the output language, the answer's shape, the checks each proposition must pass, and the
 * model options. The default, [ExtractionAssembly.DEFAULT], extracts as Dice always has: one call per
 * chunk with [template], answered as [PropositionsResult], unchecked. [ExtractionAssembly.SMALL_MODEL]
 * is for small local models. See [ExtractionAssembly]. When a chunk is asked about in several calls
 * and one fails, only that unit's propositions are lost, with a warning logged; when every call fails
 * (or the only one does), the first failure is thrown.
 * @param droppedListener Told of each proposition one of the assembly's checks drops. Drops are logged
 * at debug level either way.
 *
 * When [template] is null the assembly's format names the template; a template set with
 * [withTemplate] wins over the format's, and must ask for the format's answer shape. The [examples]
 * are typed to [PropositionsResult], so they are sent only with a format that answers as one.
 */
data class LlmPropositionExtractor(
    private val llmOptions: LlmOptions,
    private val ai: Ai,
    private val template: String? = null,
    private val examples: List<CreationExample<PropositionsResult>> = emptyList(),
    override val schemaAdherence: SchemaAdherence = SchemaAdherence.DEFAULT,
    val existingPropositionsToShow: Int = 100,
    private val propositionRepository: PropositionRepository? = null,
    val perspective: ExtractionPerspective = ExtractionPerspective.ALL,
    val assembly: ExtractionAssembly = ExtractionAssembly.DEFAULT,
    private val droppedListener: DroppedPropositionListener? = null,
) : PropositionExtractor, ExtractionConfig {

    /**
     * The constructor as it was before extraction assemblies, kept so code compiled against it, Java
     * included, still links. It uses [ExtractionAssembly.DEFAULT].
     */
    constructor(
        llmOptions: LlmOptions,
        ai: Ai,
        template: String,
        examples: List<CreationExample<PropositionsResult>>,
        schemaAdherence: SchemaAdherence,
        existingPropositionsToShow: Int,
        propositionRepository: PropositionRepository?,
        perspective: ExtractionPerspective,
    ) : this(
        llmOptions = llmOptions,
        ai = ai,
        template = template as String?,
        examples = examples,
        schemaAdherence = schemaAdherence,
        existingPropositionsToShow = existingPropositionsToShow,
        propositionRepository = propositionRepository,
        perspective = perspective,
        assembly = ExtractionAssembly.DEFAULT,
        droppedListener = null,
    )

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

    /**
     * Set the strategies extraction is assembled from, such as [ExtractionAssembly.SMALL_MODEL].
     * A template set with [withTemplate] still wins over the assembly's prompt.
     */
    fun withAssembly(assembly: ExtractionAssembly): LlmPropositionExtractor {
        return this.copy(
            assembly = assembly,
        )
    }

    /**
     * Set the listener told of each proposition the assembly's checks drop.
     */
    fun withDroppedListener(listener: DroppedPropositionListener): LlmPropositionExtractor {
        return this.copy(
            droppedListener = listener,
        )
    }

    /** The template each call renders: the one set on this extractor, else the assembly's. */
    private val effectiveTemplate: String
        get() = template ?: assembly.format.template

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
        val units = assembly.units.units(chunk)
        val options = assembly.llm.tune(llmOptions)
        val found = ArrayList<SuggestedProposition>()
        val failures = ArrayList<Exception>()

        for (unit in units) {
            // A chunk asked about in several calls stops between them when its thread is interrupted.
            if (units.size > 1 && Thread.interrupted()) throw InterruptedException()
            val model = TemplateModel(
                context = context,
                chunk = chunk,
                schemaAdherence = schemaAdherence,
                existingPropositions = existingPropositions,
                // A per-call perspective on the context overrides this
                // extractor's instance default; otherwise unchanged.
                perspective = context.perspective ?: perspective,
                unit = unit,
                language = assembly.language.languageFor(unit, context),
                standings = assembly.format.standings,
            )
            val answer = try {
                ask(assembly.format, options, model, context)
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                // One call's failure loses only its unit's propositions; a chunk asked about in one call,
                // or whose every call fails, fails as a whole, as it always has.
                if (units.size == 1) throw e
                failures += e
                logger.warn("Extraction of unit {} of {} of chunk {} failed: {}", unit.index, units.size, chunk.id, e.javaClass.name)
                logger.debug("Extraction of unit {} of chunk {} failed", unit.index, chunk.id, e)
                continue
            }
            for (suggested in answer) {
                when (val verdict = assembly.check(suggested, unit)) {
                    is PropositionVerdict.Kept -> found += withProvenance(verdict.proposition, unit)
                    is PropositionVerdict.Dropped -> {
                        logger.debug("Dropped a proposition from chunk {}: {}", chunk.id, verdict.reason)
                        droppedListener?.dropped(suggested, verdict.reason, chunk, unit)
                    }
                }
            }
        }

        if (units.isNotEmpty() && failures.size == units.size) {
            throw failures.first().apply { failures.filter { it !== this }.forEach(::addSuppressed) }
        }

        logger.debug("Extracted {} propositions from chunk {}", found.size, chunk.id)

        return SuggestedPropositions(
            chunkId = chunk.id,
            propositions = found,
        )
    }

    /**
     * [proposition] with where it came from, as Dice knows it from [unit] (the turn it was asked about),
     * added to its metadata. Unchanged when the unit is no turn, as in a whole-chunk extraction.
     */
    private fun withProvenance(proposition: SuggestedProposition, unit: ExtractionUnit): SuggestedProposition {
        val provenance = unit.provenance
        return if (provenance.isEmpty()) proposition else proposition.copy(metadata = proposition.metadata + provenance)
    }

    /**
     * Asks the model about one unit, with the assembly's format.
     *
     * @param format the format
     * @param options the model options for the call
     * @param model the template model
     * @param context the context, whose prompt variables go to the template too
     * @return the suggested propositions in the answer
     */
    private fun <R : Any> ask(
        format: ExtractionFormat<R>,
        options: LlmOptions,
        model: TemplateModel,
        context: SourceAnalysisContext,
    ): List<SuggestedProposition> {
        val creating = ai
            .withLlm(options)
            .withId("extract-propositions")
            .creating(format.resultType)
        val withExamples = if (format.resultType == PropositionsResult::class.java) {
            @Suppress("UNCHECKED_CAST")
            creating.withExamples(examples as List<CreationExample<R>>)
        } else {
            if (examples.isNotEmpty()) {
                logger.debug("Not sending {} examples: the assembly's format does not answer as PropositionsResult", examples.size)
            }
            creating
        }
        val result = withExamples.fromTemplate(
            templateName = effectiveTemplate,
            model = mapOf("model" to model) + context.promptVariables,
        )
        return format.propositions(result, model.unit ?: ExtractionUnit.of(model.chunk))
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

            suggested.toProposition(chunkIds = listOf(suggestedPropositions.chunkId), contextId = context.contextId)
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
 * Class for parsing LLM output.
 */
data class PropositionsResult(
    val propositions: List<SuggestedProposition>,
)
