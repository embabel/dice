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
package com.embabel.dice.pipeline

import com.embabel.agent.rag.model.Chunk
import com.embabel.dice.common.attemptCatching
import com.embabel.dice.common.ContentHasher
import com.embabel.dice.common.DiceEventListener
import com.embabel.dice.common.NewEntity
import com.embabel.dice.common.VetoedEntity
import com.embabel.dice.common.ExtractionBatchCompleted
import com.embabel.dice.common.PropositionContradicted
import com.embabel.dice.common.PropositionDiscovered
import com.embabel.dice.common.PropositionGeneralized
import com.embabel.dice.common.PropositionMerged
import com.embabel.dice.common.PropositionReinforced
import com.embabel.dice.common.PropositionRoutedToReview
import com.embabel.dice.common.SafeDiceEventListener
import com.embabel.dice.common.SourceAnalysisContext
import com.embabel.dice.common.SuggestedEntities
import com.embabel.dice.common.UngroundedMentionsFound
import com.embabel.dice.common.NameNormalizer
import com.embabel.dice.common.filter.GroundedMentionFilter
import com.embabel.dice.common.filter.MentionFilter
import com.embabel.dice.common.resolver.ChainedEntityResolver
import com.embabel.dice.common.resolver.InMemoryEntityResolver
import com.embabel.dice.common.resolver.KnownEntityResolver
import com.embabel.dice.common.support.Sha256ContentHasher
import com.embabel.dice.incremental.BookmarkKey
import com.embabel.dice.incremental.ChunkHistoryStore
import com.embabel.dice.incremental.HashKey
import com.embabel.dice.incremental.ProcessedChunkRecord
import com.embabel.dice.incremental.WindowItems
import com.embabel.dice.proposition.MentionKey
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.PropositionExtractor
import com.embabel.dice.proposition.PropositionRepository
import com.embabel.dice.proposition.SuggestedPropositions
import com.embabel.dice.provenance.ContentAddressedLocator
import com.embabel.dice.provenance.ProvenanceEntry
import com.embabel.dice.proposition.revision.PropositionReviser
import com.embabel.dice.proposition.revision.InRunPropositions
import com.embabel.dice.proposition.revision.RevisionResult
import org.slf4j.LoggerFactory
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Pipeline for extracting propositions from chunks.
 * Coordinates extraction and entity resolution.
 *
 * ## Construction
 *
 * There is no public constructor. The only entry point is the companion factory
 * [withExtractor], which seeds a pipeline with a [PropositionExtractor]. From there,
 * configure the pipeline with the fluent copy-builders, each of which returns a new
 * instance:
 * - [withRevision] — compare new propositions against existing ones
 * - [withMentionFilter] — drop low-quality entity mentions before resolution
 * - [withEventListener] — observe pipeline events
 * - [withExecutionStrategy] — control how the extraction stage is dispatched
 * - [withUngroundedMentions]: keep or drop mentions the grounding check rejects, by default those
 *   neither in their proposition's text nor naming a known entity the text names
 * - [withMentionGrounding]: replace the check that decides whether a mention is grounded
 *
 * Example usage:
 * ```kotlin
 * val pipeline = PropositionPipeline
 *     .withExtractor(LlmPropositionExtractor(ai))
 *     .withRevision(reviser, propositionRepository)  // Optional
 *
 * val result = pipeline.process(chunks, context)
 * ```
 *
 * ## This pipeline does NOT persist anything
 *
 * [process], [processChunk], and [processOnce] all return **UNSAVED** results. The pipeline
 * writes nothing to any repository on its own. To make results durable, the caller MUST
 * persist them explicitly via
 * [PersistablePropositions.persist][PersistablePropositions.persist], passing a
 * `propositionRepository` and a `namedEntityDataRepository`, within the caller's own
 * transaction scope. If you do not call `persist`, nothing is stored — the returned result
 * is discarded when it goes out of scope.
 *
 * When a [PropositionReviser] is configured with a [PropositionRepository], the pipeline
 * will compare new propositions against existing ones and classify them as new, merged,
 * reinforced, or contradicted. Revision still does not persist — the classified results
 * must be persisted by the caller as above.
 */
class PropositionPipeline private constructor(
    private val extractor: PropositionExtractor,
    private val reviser: PropositionReviser? = null,
    private val propositionRepository: PropositionRepository? = null,
    private val mentionFilter: MentionFilter? = null,
    eventListener: DiceEventListener = DiceEventListener.DEV_NULL,
    private val executionStrategy: ExtractionExecutionStrategy = SerialExtractionStrategy,
    private val ungroundedMentions: UngroundedMentionHandling = UngroundedMentionHandling.KEEP,
    /** The grounding check given to [withMentionGrounding], or null for the built-in one. */
    private val suppliedGroundingCheck: MentionFilter? = null,
    private val mentionFilterHandling: RejectedMentionHandling = RejectedMentionHandling.LEAVE_UNRESOLVED,
    /** The rules this pipeline uses to decide when two entity names are the same. */
    val nameNormalizer: NameNormalizer = NameNormalizer.standard(),
) {

    /** The grounding check in use: the one supplied, or the built-in one with this pipeline's name rules. */
    private val groundingCheck: MentionFilter =
        suppliedGroundingCheck ?: GroundedMentionFilter().withNameNormalizer(nameNormalizer)

    /** The original listener as supplied — propagated verbatim through `with*` copies to avoid wrapping it multiple times. */
    private val rawEventListener: DiceEventListener = eventListener

    /** The listener used for all emissions, wrapped in [SafeDiceEventListener] so a throwing listener can never abort a run. */
    private val eventListener: DiceEventListener = SafeDiceEventListener(eventListener)

    companion object {

        /**
         * Starting point for building a pipeline — seed it with a [PropositionExtractor], then
         * chain additional configuration via the `with*` methods.
         *
         * @param extractor the extractor to use for proposition extraction
         * @return a new pipeline instance
         */
        @JvmStatic
        fun withExtractor(extractor: PropositionExtractor): PropositionPipeline =
            PropositionPipeline(extractor)
    }

    private val logger = LoggerFactory.getLogger(PropositionPipeline::class.java)

    /**
     * Maps the pipeline's handling of ungrounded mentions to the handling of a grounding rejection.
     *
     * @return the handling for mentions the grounding check rejects
     */
    private fun groundingHandling(): RejectedMentionHandling = when (ungroundedMentions) {
        UngroundedMentionHandling.KEEP -> RejectedMentionHandling.KEEP
        UngroundedMentionHandling.DROP -> RejectedMentionHandling.DROP
    }

    /** Whether revision is enabled for this pipeline */
    val hasRevision: Boolean get() = reviser != null

    /**
     * Add a reviser to compare new propositions against existing ones.
     * When enabled, propositions are classified as new, merged, reinforced, or contradicted.
     *
     * @param reviser The proposition reviser to use
     * @param propositionRepository Repository containing existing propositions to compare against
     * @return A new pipeline instance with revision enabled
     */
    fun withRevision(reviser: PropositionReviser, propositionRepository: PropositionRepository): PropositionPipeline =
        PropositionPipeline(extractor, reviser, propositionRepository, mentionFilter, rawEventListener, executionStrategy, ungroundedMentions, suppliedGroundingCheck, mentionFilterHandling, nameNormalizer)

    /**
     * Add a mention filter to validate entity mentions before creating entities.
     * A mention the filter rejects is not resolved and stays on its proposition.
     * The pipeline applies the filter for every extractor and hands the extractor no filter.
     *
     * @param filter The mention filter to use
     * @return A new pipeline instance with mention filtering enabled
     */
    fun withMentionFilter(filter: MentionFilter): PropositionPipeline =
        withMentionFilter(filter, RejectedMentionHandling.LEAVE_UNRESOLVED)

    /**
     * Add a mention filter and choose what happens to a mention it rejects.
     *
     * With [RejectedMentionHandling.KEEP] the rejection is only reported, and the mention is
     * resolved and stays on its proposition. With [RejectedMentionHandling.LEAVE_UNRESOLVED] the
     * mention is not offered to the entity resolver and stays on its proposition. With
     * [RejectedMentionHandling.DROP] the mention is not offered to the entity resolver and is
     * taken off its proposition. The proposition itself is always kept.
     *
     * The pipeline applies the filter for every extractor and hands the extractor no filter.
     * Every rejection is listed in [ChunkPropositionResult.rejectedMentions].
     *
     * @param filter The mention filter to use
     * @param handling What happens to a mention the filter rejects
     * @return A new pipeline instance with that filter and handling
     */
    fun withMentionFilter(filter: MentionFilter, handling: RejectedMentionHandling): PropositionPipeline =
        PropositionPipeline(extractor, reviser, propositionRepository, filter, rawEventListener, executionStrategy, ungroundedMentions, suppliedGroundingCheck, handling, nameNormalizer)

    /**
     * Replace the check that decides whether a mention is grounded. The default is
     * [GroundedMentionFilter]. [withUngroundedMentions] still chooses whether a mention the check
     * rejects is kept or dropped.
     *
     * The check answers one question: is the mention supported by the text of its proposition.
     * Its rejections are reported as ungrounded mentions, with reason
     * [UngroundedMention.Reason.BLANK_SPAN] for a blank span and
     * [UngroundedMention.Reason.SPAN_NOT_IN_PROPOSITION] for any other. The check's own reason is
     * kept on [RejectedMention.reason] in [ChunkPropositionResult.rejectedMentions]. A rule about
     * anything else goes in [withMentionFilter].
     *
     * @param check The grounding check to use
     * @return A new pipeline instance with that grounding check
     */
    fun withMentionGrounding(check: MentionFilter): PropositionPipeline =
        PropositionPipeline(extractor, reviser, propositionRepository, mentionFilter, rawEventListener, executionStrategy, ungroundedMentions, check, mentionFilterHandling, nameNormalizer)

    /**
     * Register a listener for pipeline events.
     *
     * When set, [process] emits one aggregate [ExtractionBatchCompleted] per run, and — when a
     * reviser is also configured — [processChunk] emits one per-proposition "candidate" event per
     * [RevisionResult] (revision-only). These candidate events are **pre-persistence** signals:
     * the canonical durable signal is `PropositionPersisted`, emitted by the repository decorator.
     * Each chunk in which the grounding check rejects a mention also emits one
     * [UngroundedMentionsFound]. With the default check, that is a mention whose span is not in its
     * proposition's text as whole words and that does not name a known entity the text names.
     * Every rejected mention, from the grounding check or the mention filter, is also listed on the
     * chunk result in [ChunkPropositionResult.rejectedMentions].
     *
     * Defaults to [DiceEventListener.DEV_NULL]; behavior is unchanged when no listener is set.
     *
     * @param listener The listener to receive [com.embabel.dice.common.DiceEvent]s
     * @return A new pipeline instance with the listener registered
     */
    fun withEventListener(listener: DiceEventListener): PropositionPipeline =
        PropositionPipeline(extractor, reviser, propositionRepository, mentionFilter, listener, executionStrategy, ungroundedMentions, suppliedGroundingCheck, mentionFilterHandling, nameNormalizer)

    /**
     * Set the [ExtractionExecutionStrategy] used to dispatch the stateless per-chunk
     * extraction stage of [process].
     *
     * Defaults to [SerialExtractionStrategy] (the fully sequential default).
     *  [ParallelExtractionStrategy] and [BatchedExtractionStrategy] only affect
     * the extraction stage; the resolver-touching resolution stage always stays serial, so
     * cross-chunk entity identity is preserved regardless of strategy.
     *
     * Enabling Parallel/Batched(`batchSize > 1`) in production is gated on verifying extractor
     * thread-safety — see [ExtractionExecutionStrategy] for the thread-safety verification requirement.
     *
     * @param strategy the execution strategy to use
     * @return A new pipeline instance with the strategy registered
     */
    fun withExecutionStrategy(strategy: ExtractionExecutionStrategy): PropositionPipeline =
        PropositionPipeline(extractor, reviser, propositionRepository, mentionFilter, rawEventListener, strategy, ungroundedMentions, suppliedGroundingCheck, mentionFilterHandling, nameNormalizer)

    /**
     * Choose what happens to a mention the grounding check rejects. With the default check,
     * [GroundedMentionFilter], that is a mention whose span is not in the text of its proposition
     * at word edges and that does not name, by name or alias, a known entity the text names.
     * [withMentionGrounding] replaces the check.
     *
     * With [UngroundedMentionHandling.KEEP], the default, such mentions go through exactly as the
     * extractor returned them: they are resolved like any other mention and stay on the
     * proposition. With [UngroundedMentionHandling.DROP] they are taken off their proposition
     * before entity resolution, so they can't be resolved, minted as new entities, or left on
     * the result. The proposition itself is always kept, even if it loses every mention.
     *
     * Either way, the ungrounded mentions are reported to the event listener as one
     * [UngroundedMentionsFound] per chunk, and listed on the chunk result in
     * [ChunkPropositionResult.rejectedMentions].
     *
     * A dropped mention takes its suggested id with it; no other mention inherits it.
     *
     * @param handling whether to keep or drop ungrounded mentions
     * @return A new pipeline instance with that handling
     */
    fun withUngroundedMentions(handling: UngroundedMentionHandling): PropositionPipeline =
        PropositionPipeline(extractor, reviser, propositionRepository, mentionFilter, rawEventListener, executionStrategy, handling, suppliedGroundingCheck, mentionFilterHandling, nameNormalizer)

    /**
     * Choose the rules that decide when two entity names are the same.
     *
     * The pipeline uses one normalizer for everything it compares by name: the built-in grounding
     * check, the match against the known entities of the analysis, and the entities it remembers
     * between the chunks of one run. The default is [NameNormalizer.standard], which applies
     * English person-name rules to entities labelled `Person` and only collapses whitespace for
     * everything else.
     *
     * Give the same normalizer to the entity resolver in your analysis context, and to
     * `IncrementalPropositionExtraction.withNameNormalizer` when you use it, so a name the
     * pipeline treats as known is resolved the same way there. A grounding check you supplied
     * through [withMentionGrounding] is left as it is, a [GroundedMentionFilter] with its own
     * normalizer included.
     *
     * Java:
     * ```java
     * PropositionPipeline pipeline = PropositionPipeline.withExtractor(extractor)
     *     .withNameNormalizer(PersonNameNormalizer.english().withPersonLabels("Person", "Contact"));
     * ```
     *
     * @param nameNormalizer the rules to use
     * @return A new pipeline instance with those rules
     */
    fun withNameNormalizer(nameNormalizer: NameNormalizer): PropositionPipeline =
        PropositionPipeline(extractor, reviser, propositionRepository, mentionFilter, rawEventListener, executionStrategy, ungroundedMentions, suppliedGroundingCheck, mentionFilterHandling, nameNormalizer)

    /**
     * Carries the resolver-free output of the extraction stage for a single chunk so it can be produced
     * concurrently. The resolution stage picks this up serially to do entity resolution. See [process].
     */
    private class ExtractionStageResult(
        val chunk: Chunk,
        val screening: ScreeningOutcome,
        val suggestedEntities: SuggestedEntities,
    )

    /**
     * Extraction stage — extract propositions and convert mentions to suggested entities.
     * Touches no entity resolver, so it is safe to run concurrently across chunks.
     */
    private fun extractStage(chunk: Chunk, context: SourceAnalysisContext): ExtractionStageResult {
        logger.debug("Processing chunk: {}", chunk.id)

        // Step 1: Extract propositions from chunk
        val extracted = extractor.extract(chunk, context)
        logger.debug("Extracted {} propositions", extracted.propositions.size)

        // Check every mention against its own proposition before any of them can become a
        // resolver candidate. In DROP mode the ungrounded mentions leave both the propositions
        // and the candidates for entity creation. In KEEP mode nothing changes but the report.
        // The caller's filter runs here too, so the extractor is handed no filter and judges each
        // proposition once.
        val screening = MentionScreening.screen(
            chunkId = chunk.id,
            extracted = extracted,
            context = context,
            grounding = groundingCheck,
            groundingHandling = groundingHandling(),
            filter = mentionFilter,
            filterHandling = mentionFilterHandling,
        )

        // Step 2: Convert mentions to suggested entities (include source text for context)
        val suggestedEntities = extractor.toSuggestedEntities(
            screening.candidates,
            context,
            chunk.text,
            null
        )
        logger.debug("Created {} suggested entities", suggestedEntities.suggestedEntities.size)

        return ExtractionStageResult(chunk, screening, suggestedEntities)
    }

    /**
     * Logs one line of counts for the mentions rejected in a chunk.
     *
     * The line is a warning when any rejected mention was dropped or left unresolved, and a debug
     * message when every rejected mention was only reported. Spans and reasons are logged at debug
     * level only, because a span is source text and a reason can quote it.
     *
     * @param chunkId the id of the chunk
     * @param rejected every rejection of the chunk, from the grounding check and the mention filter
     */
    private fun logRejections(chunkId: String, rejected: List<RejectedMention>) {
        if (rejected.isEmpty()) return
        val grounding = rejected.filter { it.check == RejectedMention.Check.GROUNDING }
        val filter = rejected.filter { it.check == RejectedMention.Check.FILTER }
        val message = "Chunk {}: {} mention(s) rejected (grounding: {} rejected, {} dropped; filter: {} rejected, {} left unresolved, {} dropped)"
        val arguments = arrayOf<Any>(
            chunkId,
            rejected.size,
            grounding.size,
            grounding.count { it.handling == RejectedMentionHandling.DROP },
            filter.size,
            filter.count { it.handling == RejectedMentionHandling.LEAVE_UNRESOLVED },
            filter.count { it.handling == RejectedMentionHandling.DROP },
        )
        if (rejected.any { it.handling != RejectedMentionHandling.KEEP }) {
            logger.warn(message, *arguments)
        } else {
            logger.debug(message, *arguments)
        }
        rejected.forEach {
            logger.debug("Rejected mention '{}' in chunk {} ({}, {}): {}", it.mention.span, chunkId, it.check, it.handling, it.reason)
        }
    }

    /**
     * Takes the resolved id off each mention that a check left unresolved.
     *
     * Resolution assigns ids by span and type, so a mention left unresolved would otherwise get the
     * id of an accepted mention with the same span and type. The extractor returns one proposition
     * per screened proposition, in order, with the mentions in order, so the verdicts are applied
     * by position. A resolved proposition that does not line up with its screened one, by count or
     * by each mention's span and type, cannot be matched safely: when the chunk had any mention left
     * unresolved or dropped, every resolved id in such a proposition is taken off, and one warning
     * with counts is logged.
     *
     * @param chunkId the id of the chunk, for the warning
     * @param propositions the propositions the extractor resolved
     * @param screened the screened propositions they were resolved from
     * @param unresolved for each screened proposition, the positions of mentions to leave unresolved
     * @param removedAny true when a check left any mention of the chunk unresolved or dropped it
     * @return [propositions] when nothing changes, otherwise a copy without those ids
     */
    private fun leaveUnresolved(
        chunkId: String,
        propositions: List<Proposition>,
        screened: SuggestedPropositions,
        unresolved: List<Set<Int>>,
        removedAny: Boolean,
    ): List<Proposition> {
        if (!removedAny) return propositions
        val sameCount = propositions.size == screened.propositions.size
        var misaligned = 0
        var cleared = 0
        val result = propositions.mapIndexed { index, proposition ->
            val twin = if (sameCount) screened.propositions[index] else null
            val aligned = twin != null && proposition.mentions.map { MentionKey.from(it) } == twin.mentions.map { MentionKey.from(it) }
            val clear = if (aligned) unresolved.getOrNull(index).orEmpty() else proposition.mentions.indices.toSet()
            if (!aligned) misaligned++
            val withId = clear.filter { proposition.mentions[it].resolvedId != null }
            if (withId.isEmpty()) return@mapIndexed proposition
            if (!aligned) cleared += withId.size
            proposition.copy(mentions = proposition.mentions.mapIndexed { position, mention ->
                if (position in clear) mention.copy(resolvedId = null) else mention
            })
        }
        if (misaligned > 0) {
            logger.warn(
                "{} returned {} propositions for {} screened in chunk {}; {} did not line up with what it was given, " +
                    "so the pipeline cleared every id in them ({} mentions left unresolved)",
                extractor::class.java.name, propositions.size, screened.propositions.size, chunkId, misaligned, cleared,
            )
        }
        return result
    }

    /**
     * Resolution stage: resolves entities through the shared cross-chunk resolver, applies the
     * resolutions and optionally revises against existing propositions. It must stay serial so all
     * chunks share the same entity identity within a single [process] run.
     *
     * @param extraction the extracted propositions and suggested entities for one chunk
     * @param context the analysis context
     * @param extraGrounding ids added to each proposition's grounding before revision, so an id
     * the stored proposition does not hold counts as new evidence
     * @param inRun the run's view of the repository, which holds the copies earlier chunks in the
     * run produced, or null to revise against the repository alone
     * @return the resolved, and possibly revised, propositions for the chunk
     */
    private fun resolveStage(
        extraction: ExtractionStageResult,
        context: SourceAnalysisContext,
        extraGrounding: List<String> = emptyList(),
        inRun: InRunPropositions? = null,
    ): ChunkPropositionResult.Success {
        val chunk = extraction.chunk
        val suggestedPropositions = extraction.screening.result
        val suggestedEntities = extraction.suggestedEntities
        val ungrounded = extraction.screening.ungrounded

        // Reported here rather than in the extraction stage because this stage is always serial,
        // so listeners are never called from several threads at once.
        logRejections(chunk.id, extraction.screening.rejected)
        if (ungrounded.isNotEmpty()) {
            eventListener.onEvent(
                UngroundedMentionsFound(context.contextId, chunk.id, ungrounded, ungroundedMentions)
            )
        }

        // Step 3: Resolve entities using existing resolver (wrapped with known entities)
        val resolver = KnownEntityResolver.withKnownEntities(context.knownEntities, context.entityResolver, nameNormalizer)
        val rawResolutions = resolver.resolve(suggestedEntities, context.schema)
        // Minting gate: unless this analysis opted in (SourceAnalysisContext.mintNewEntities),
        // a mention the resolver could not match is VETOED, not minted — the mention stays
        // unresolved (no resolvedId), so no phantom entity node is persisted and no edge can
        // be projected to one. Matches to EXISTING entities are unaffected.
        val resolutions = if (context.mintNewEntities) {
            // Stamp caller-supplied base properties (ownership/scoping) onto every
            // minted entity; stamped values win over extractor-supplied keys.
            if (context.mintedEntityProperties.isEmpty()) rawResolutions else rawResolutions.copy(
                resolutions = rawResolutions.resolutions.map { r ->
                    if (r is NewEntity) NewEntity(
                        r.suggested.copy(properties = r.suggested.properties + context.mintedEntityProperties),
                    ) else r
                },
            )
        } else rawResolutions.copy(
            resolutions = rawResolutions.resolutions.map { r ->
                if (r is NewEntity) VetoedEntity(r.suggested) else r
            },
        )
        if (!context.mintNewEntities) {
            val wouldMint = rawResolutions.resolutions.count { it is NewEntity }
            if (wouldMint > 0) {
                logger.debug("Minting disabled for this analysis: vetoed {} unmatched mention(s)", wouldMint)
            }
        }
        logger.debug("Resolved {} entities", resolutions.resolutions.size)

        // Step 4: Apply resolutions to create final propositions, each stamped with provenance
        // back to its source chunk. Done before revision so merges union the entries and a brand
        // new proposition keeps its grounding.
        val stamped = stampProvenance(
            leaveUnresolved(
                chunk.id,
                groundOnThisWindow(extractor.resolvePropositions(suggestedPropositions, resolutions, context), chunk, context),
                suggestedPropositions,
                extraction.screening.unresolved,
                extraction.screening.rejected.any { it.handling != RejectedMentionHandling.KEEP },
            ),
            chunk,
            context,
        )
        val propositions = if (extraGrounding.isEmpty()) stamped
        else stamped.map { it.withGroundingNotHeld(extraGrounding) }
        logger.debug("Created {} propositions", propositions.size)

        // Step 5: Optionally revise propositions against existing ones
        var chunkLayer: InRunPropositions? = null
        val revisionResults = if (reviser != null && propositionRepository != null) {
            // This chunk revises through its own layer, so a failure part way through leaves the
            // run's view untouched. The results join the run's view only once the chunk succeeds.
            val layer = InRunPropositions.layeredOver(inRun ?: propositionRepository)
            chunkLayer = layer
            // A reviser can hand back a copy without the extra ids, as when it treats the
            // proposition as a replay, so they are added again before anything reports or saves it.
            val results = reviser.reviseAll(propositions, layer).map { it.withAdditionalGrounding(extraGrounding) }
            val stats = PropositionExtractionStats.from(results)
            logger.debug(
                "Revised {} propositions: {} new, {} merged, {} reinforced, {} contradicted",
                results.size,
                stats.newCount,
                stats.mergedCount,
                stats.reinforcedCount,
                stats.contradictedCount,
            )
            // Emit one pre-persistence candidate event per RevisionResult (revision-only).
            // These are early signals; the canonical durable event is PropositionPersisted,
            // emitted by the repository decorator when the result is actually saved.
            // A replay changes nothing, so it emits nothing.
            results.filterNot { it.isReplay }.forEach { revision ->
                val event = when (revision) {
                    is RevisionResult.New -> PropositionDiscovered(revision.proposition)
                    is RevisionResult.Merged -> PropositionMerged(revision.original, revision.revised)
                    is RevisionResult.Reinforced -> PropositionReinforced(revision.original, revision.revised)
                    is RevisionResult.Contradicted -> PropositionContradicted(
                        revision.original.contextId,
                        revision.original,
                        revision.new,
                    )
                    is RevisionResult.Generalized -> PropositionGeneralized(
                        revision.proposition,
                        revision.generalizes,
                    )
                }
                eventListener.onEvent(event)
                // A contradiction against a pinned original leaves the pin intact (conflict
                // protection). Surface a review signal alongside the contradiction event so the
                // contested pin can be explicitly resolved or unpinned, rather than silently
                // accumulating contradicting evidence.
                if (revision is RevisionResult.Contradicted && revision.original.pinned) {
                    eventListener.onEvent(
                        PropositionRoutedToReview(
                            revision.original,
                            reason = "pinned proposition contradicted by newer evidence; resolve the conflict or unpin",
                        )
                    )
                }
            }
            results
        } else {
            emptyList()
        }

        if (inRun != null) chunkLayer?.publishTo(revisionResults, inRun)
        return ChunkPropositionResult.Success(
            chunkId = chunk.id,
            suggestedPropositions = suggestedPropositions,
            entityResolutions = resolutions,
            propositions = propositions,
            revisionResults = revisionResults,
            rejectedMentions = extraction.screening.rejected,
        )
    }

    /**
     * Grounds a proposition on the whole chunk when its grounding names a window item that is not
     * one of this chunk's items in this context.
     *
     * The LLM extractor keeps a suggestion's grounding when it is made of item ids, so a suggestion
     * can arrive carrying item ids from another context (extracted in one context and resolved in
     * another), an id for an item this window does not hold, or an item id on an ordinary chunk
     * that has no items at all. Kept, those would point the fact at items this read never saw, so
     * the fact falls back to the chunk id, just as it does when the extractor cannot map a label.
     *
     * Only item-style ids are checked (see [isItemStyleId]), and the chunk's own id is never
     * counted as one, since the analyzer gives a window chunk a version 8 id of the same shape.
     * Any other grounding, such as the ids
     * a custom extractor writes for other chunks (random UUIDs from `Chunk.create` included), and
     * an empty grounding, pass through exactly as the extractor wrote them, as they always have. A
     * fact grounded on this window's own items keeps them, so reading an item again in a later
     * window still counts as a replay.
     *
     * @param propositions the propositions the extractor resolved for [chunk]
     * @param chunk the chunk they were read from
     * @param context the analysis context the chunk is being read in
     * @return [propositions], with any grounding that names someone else's items replaced by the chunk id
     */
    private fun groundOnThisWindow(
        propositions: List<Proposition>,
        chunk: Chunk,
        context: SourceAnalysisContext,
    ): List<Proposition> {
        if (propositions.none { p -> p.grounding.any { it != chunk.id && isItemStyleId(it) } }) return propositions
        val ownIds = WindowItems.of(chunk, context.contextId.value).mapTo(HashSet()) { it.id }
        return propositions.map { proposition ->
            val foreign = proposition.grounding.any { it != chunk.id && isItemStyleId(it) && it !in ownIds }
            if (foreign) proposition.copy(grounding = listOf(chunk.id)) else proposition
        }
    }

    /**
     * Whether [id] looks like a window item's grounding id: a canonical UUID of version 8.
     *
     * [WindowItems.groundingId] always stamps version 8 onto its hash (WindowItem.kt line 200,
     * `or GROUNDING_VERSION_8`), while chunk ids from `Chunk.create` are random version 4 UUIDs. So
     * checking the version keeps another chunk's id from being mistaken for a foreign item.
     */
    private fun isItemStyleId(id: String): Boolean =
        WindowItems.isUuid(id) && java.util.UUID.fromString(id).version() == 8

    /**
     * Stamp each proposition with provenance linking it back to the chunk it came from.
     *
     * A proposition grounded on the items of an incremental window gets one [ProvenanceEntry] per
     * grounding id, in grounding order. It counts as grounded on items when its grounding is not
     * empty and every id in it is the id of one of [WindowItems.of] for this chunk in this context. Each such entry
     * is built only from values that stay the same in every window holding the item: the chunk id
     * is the item's grounding id, the content hash is a hash of the item's own text (its label left
     * out), and the locator is the caller's [SourceAnalysisContext.sourceLocator] or else a
     * [ContentAddressedLocator] over that hash. The offsets and the source revision are left out,
     * since they change as the window moves and the conversation grows, and would make the same
     * item look like new evidence each time it is read again.
     *
     * Every other proposition gets one entry for the whole chunk. Its locator is the caller's
     * [SourceAnalysisContext.sourceLocator] when known (a file, a URI, a connector record);
     * otherwise it falls back to a [ContentAddressedLocator] over the chunk text, which is always
     * available and grounds the fact in the exact content it was read from. The entry also carries
     * the chunk id and a content hash, so a consumer can trace a proposition to its source without
     * the source needing to be a stored entity first. When the caller also supplied a
     * [SourceAnalysisContext.sourceRevision], its opaque revision string rides along on this entry.
     * The context has already checked that the revision names this locator, so a fallback
     * content-addressed locator never picks up somebody else's revision.
     */
    private fun stampProvenance(
        propositions: List<Proposition>,
        chunk: Chunk,
        context: SourceAnalysisContext,
    ): List<Proposition> {
        if (propositions.isEmpty()) return propositions
        val contentHash = Sha256ContentHasher.hash(chunk.text)
        val entry = ProvenanceEntry(
            locator = context.sourceLocator ?: ContentAddressedLocator(contentHash),
            chunkId = chunk.id,
            contentHash = contentHash,
            sourceRevision = context.sourceRevision?.sourceRevision,
        )
        val itemsById = WindowItems.of(chunk, context.contextId.value).associateBy { it.id }
        if (itemsById.isEmpty()) return propositions.map { it.withProvenanceEntries(listOf(entry)) }
        return propositions.map { proposition ->
            val grounding = proposition.grounding
            if (grounding.isEmpty() || !itemsById.keys.containsAll(grounding)) {
                proposition.withProvenanceEntries(listOf(entry))
            } else {
                proposition.withProvenanceEntries(
                    grounding.map { id ->
                        val item = itemsById.getValue(id)
                        val itemHash = itemContentHash(chunk.text.substring(item.startOffset, item.endOffset))
                        ProvenanceEntry(
                            locator = context.sourceLocator ?: ContentAddressedLocator(itemHash),
                            chunkId = item.id,
                            contentHash = itemHash,
                        )
                    }
                )
            }
        }
    }

    /**
     * The content hash of one item's text.
     *
     * Well-formed text hashes exactly as the shared hasher does, so hashes already stored stay
     * valid. Text with a lone surrogate would be written as a plain question mark by the UTF-8
     * encoder, making it look the same as an edit that really typed a question mark. So that text
     * is hashed from a marker byte (0xFF, which never appears in UTF-8) followed by each UTF-16 code
     * unit as two bytes, which keep every character and cannot match the bytes of any well-formed text.
     */
    private fun itemContentHash(text: String): String {
        if (!hasLoneSurrogate(text)) return Sha256ContentHasher.hash(text)
        // The charset encoders would swap a lone surrogate for a replacement, so write the code units directly.
        val bytes = ByteArray(1 + text.length * 2)
        bytes[0] = 0xFF.toByte()
        text.forEachIndexed { i, c ->
            bytes[1 + i * 2] = (c.code shr 8).toByte()
            bytes[2 + i * 2] = c.code.toByte()
        }
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        return digest.digest(bytes).joinToString("") { "%02x".format(it) }
    }

    private fun hasLoneSurrogate(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (Character.isHighSurrogate(c) && i + 1 < text.length && Character.isLowSurrogate(text[i + 1])) {
                i += 2
                continue
            }
            if (Character.isSurrogate(c)) return true
            i++
        }
        return false
    }

    /**
     * Process a single chunk through the pipeline.
     * Extracts propositions and resolves entities.
     *
     * If a reviser is configured, propositions are compared against existing ones
     * and classified. Otherwise, propositions are returned without revision.
     *
     * Note: This method does NOT persist anything — it returns UNSAVED results. The caller
     * must persist the returned entities and propositions via
     * [PersistablePropositions.persist][PersistablePropositions.persist] within its own
     * transaction scope; nothing is written to any repository otherwise.
     *
     * Single-chunk semantics are unchanged: this runs extraction then resolution serially on the
     * calling thread and propagates any extraction exception (it never produces a
     * [ChunkPropositionResult.Failed] — only the batch [process] does).
     *
     * @param chunk The chunk to process
     * @param context Configuration including schema and entity resolver
     * @return Processing result with propositions, entities, and optional revision results
     */
    fun processChunk(
        chunk: Chunk,
        context: SourceAnalysisContext,
    ): ChunkPropositionResult =
        resolveStage(extractStage(chunk, context), context)

    /**
     * Process a text once, with hash-based deduplication.
     * Ideal for one-shot ingestion of documents, notes, or other static text.
     *
     * With a history store, it records the text as processed in that store once extraction succeeds.
     * It saves no propositions and no entities.
     *
     * @param text The text to process
     * @param sourceId Identifier for the source (used for chunk metadata and bookmark tracking)
     * @param context Analysis context with schema, entity resolver, etc.
     * @param historyStore Tracks what's been processed; null to skip dedup
     * @param contentHasher Strategy for computing content hashes
     * @param additionalGrounding Extra ids that join the grounding of each proposition before
     * revision, so an id the stored proposition does not hold counts as new evidence
     * @return Result with propositions and entities, or null if already processed
     *
     * Note: This method does NOT persist anything. It returns UNSAVED results. The caller
     * must persist the returned entities and propositions via
     * [PersistablePropositions.persist][PersistablePropositions.persist] within its own
     * transaction scope; nothing is written to any repository otherwise.
     */
    @JvmOverloads
    fun processOnce(
        text: String,
        sourceId: String,
        context: SourceAnalysisContext,
        historyStore: ChunkHistoryStore? = null,
        contentHasher: ContentHasher = Sha256ContentHasher,
        additionalGrounding: List<String> = emptyList(),
    ): ChunkPropositionResult? {
        if (historyStore == null) return processText(text, sourceId, context, additionalGrounding)
        val hash = contentHasher.hash(text)
        if (historyStore.isProcessed(HashKey(context.contextId, hash))) {
            logger.debug("Content already processed (hash: {})", hash.take(8))
            return null
        }
        val result = processText(text, sourceId, context, additionalGrounding)
        historyStore.recordProcessed(
            ProcessedChunkRecord(
                bookmarkKey = BookmarkKey(context.contextId, sourceId),
                hashKey = HashKey(context.contextId, hash),
                startIndex = 0,
                endIndex = 1,
                processedAt = Instant.now(),
            )
        )
        return result
    }

    /**
     * Processes a text as a single chunk. It checks no history and records none. Like processOnce,
     * it saves no propositions: the result is unsaved.
     *
     * The source id becomes the chunk id, so the grounding of each proposition carries it.
     *
     * Note: This method does NOT persist anything. The caller must persist the result via
     * [PersistablePropositions.persist][PersistablePropositions.persist].
     *
     * @param text The text to process
     * @param sourceId Identifier for the source, used as both the chunk id and the parent id
     * @param context Analysis context with schema, entity resolver, etc.
     * @param additionalGrounding Extra ids that join the grounding of each proposition before
     * revision, so an id the stored proposition does not hold counts as new evidence
     * @return Result with propositions and entities
     */
    @JvmOverloads
    fun processText(
        text: String,
        sourceId: String,
        context: SourceAnalysisContext,
        additionalGrounding: List<String> = emptyList(),
    ): ChunkPropositionResult {
        // Use sourceId AS the chunk id, not just parentId. This makes proposition.grounding
        // carry the caller's stable sourceId (e.g. `email:<threadId>`, `file:<name>`,
        // `url:<href>`) instead of an opaque UUID, so GroundingWiringService can resolve that
        // id straight to a stored entity for one-hop provenance. A caller that passes a UUID as
        // the sourceId gets a UUID chunk id.
        val chunk = Chunk.create(text = text, parentId = sourceId, id = sourceId)
        return resolveStage(extractStage(chunk, context), context, additionalGrounding)
    }

    /**
     * Process multiple chunks through the pipeline.
     *
     * For cross-chunk entity resolution, the context's EntityResolver is wrapped with
     * an InMemoryEntityResolver via MultiEntityResolver. This ensures entities discovered
     * in earlier chunks can be recognized in later chunks without external persistence.
     *
     * An Exception in one chunk gives a Failed result for that chunk. An Error is not caught and
     * ends the run. An event listener is the exception: anything a listener throws, Error included,
     * is caught and logged, so it never stops the run.
     *
     * @param chunks The chunks to process
     * @param context Configuration including schema
     * @return Aggregated processing results
     */
    fun process(
        chunks: List<Chunk>,
        context: SourceAnalysisContext,
    ): PropositionResults {
        logger.info("Processing {} chunks{}", chunks.size, if (reviser != null) " with revision" else "")

        // Wrap the resolver with InMemoryEntityResolver for cross-chunk entity resolution.
        // Order: user's resolver first (for pre-existing entities), then in-memory (for this run's entities)
        //
        // Only do this when minting is actually enabled. InMemoryEntityResolver remembers every
        // entity it's asked to resolve so a later chunk's mention comes back as ExistingEntity
        // rather than minting a duplicate - but that memory only makes sense if the entity it
        // remembers is actually going to be created. When minting is disabled, resolveStage vetoes
        // every NewEntity instead of minting it, so nothing the in-memory resolver remembers will
        // ever exist in any repository. Wrapping the resolver anyway would let a later chunk's
        // mention resolve to ExistingEntity pointing at an id that was never created and will never
        // be found - the entity equivalent of a dangling pointer.
        val crossChunkResolver = if (context.mintNewEntities) {
            ChainedEntityResolver(listOf(context.entityResolver, InMemoryEntityResolver().withNameNormalizer(nameNormalizer)))
        } else {
            context.entityResolver
        }
        val crossChunkContext = context.copy(entityResolver = crossChunkResolver)

        // Extraction stage — resolver-free extraction, dispatched via the execution strategy (parallelizable).
        // A failed extraction yields a null slot; input order is preserved by the strategy.
        // Capture the cause per chunk so we can produce a typed Failed result in the resolution stage.
        // ConcurrentHashMap so a concurrent execution strategy can record failures safely without an
        // external lock; the resolution stage reads it only after every extraction has been joined.
        val failures = ConcurrentHashMap<String, Throwable>()
        val interruptedBefore = Thread.currentThread().isInterrupted
        val extractions: List<ExtractionStageResult?> =
            executionStrategy.execute(chunks) { chunk ->
                attemptCatching { extractStage(chunk, crossChunkContext) }
                    .getOrElse { e ->
                        logger.warn("Extraction failed for chunk {}: {}", chunk.id, e.message, e)
                        failures[chunk.id] = e
                        throw e // rethrow so the strategy turns this chunk into a null slot
                    }
            }

        // An interrupt raised during extraction is held until this run is over, so it fails only the
        // chunk it came from and not the resolution of the others. An interrupt the caller already
        // had is left in place.
        val extractionInterrupted = !interruptedBefore && Thread.interrupted()
        try {
            return resolveAndReport(chunks, extractions, failures, crossChunkContext)
        } finally {
            if (extractionInterrupted) Thread.currentThread().interrupt()
        }
    }

    /** The serial second half of [process]: resolves each extraction and reports the run. */
    private fun resolveAndReport(
        chunks: List<Chunk>,
        extractions: List<ExtractionStageResult?>,
        failures: Map<String, Throwable>,
        crossChunkContext: SourceAnalysisContext,
    ): PropositionResults {
        // Resolution stage — always serial, so all chunks share the same entity identity.
        // Resolve each non-null extraction through the shared crossChunkResolver; map null
        // slots to typed ChunkPropositionResult.Failed.
        // One view of the repository for the whole run, so a later chunk revises against the copy
        // an earlier chunk produced rather than the stored one, and both keep their evidence.
        val inRun = propositionRepository?.let { InRunPropositions.over(it) }
        val chunkResults: List<ChunkPropositionResult> = extractions.mapIndexed { i, extraction ->
            val chunkId = chunks[i].id
            if (extraction != null) {
                // Isolate per-chunk: an Exception in resolution or revision gives a Failed result for
                // this chunk only. An Error there ends the run. Listener throws never get this far,
                // because event emission goes through the safe wrapper.
                attemptCatching { resolveStage(extraction, crossChunkContext, inRun = inRun) }
                    .getOrElse { e ->
                        logger.warn("Resolution failed for chunk {}: {}", chunkId, e.message, e)
                        ChunkPropositionResult.failed(chunkId, e)
                    }
            } else {
                val cause = failures[chunkId]
                if (cause != null) {
                    ChunkPropositionResult.failed(chunkId, cause)
                } else {
                    ChunkPropositionResult.Failed(chunkId, "Extraction failed")
                }
            }
        }

        val allPropositions = chunkResults.flatMap { it.propositions }

        val result = PropositionResults(
            chunkResults = chunkResults,
            allPropositions = allPropositions,
        )

        if (result.hasRevision) {
            val stats = result.propositionExtractionStats
            logger.info(
                "Extracted {} propositions from {} chunks: {} new, {} generalized, {} merged, {} reinforced, {} contradicted, {} replayed ({} fully resolved)",
                allPropositions.size,
                chunks.size,
                stats.newCount,
                stats.generalizedCount,
                stats.mergedCount,
                stats.reinforcedCount,
                stats.contradictedCount,
                result.replayedCount,
                allPropositions.count { it.isFullyResolved() }
            )
        } else {
            logger.info(
                "Extracted {} propositions from {} chunks ({} fully resolved)",
                allPropositions.size,
                chunks.size,
                allPropositions.count { it.isFullyResolved() }
            )
        }

        // Emit exactly one aggregate event per process() carrying the run's stats.
        eventListener.onEvent(ExtractionBatchCompleted(result.propositionExtractionStats))

        return result
    }
}

/**
 * Adds [ids] to the grounding of every proposition this result will persist — both the
 * plain extracted list and, when revision ran, the revised propositions that will actually
 * be saved.
 *
 * Used by [PropositionPipeline.processOnce]'s `additionalGrounding` so callers can attach
 * the source records a proposition came from, beyond the primary `sourceId`. Grounding ids
 * that resolve to a stored entity become `GROUNDED_IN` edges in the downstream provenance
 * pass, using the same mechanism as the primary `sourceId`. No-op when the list is empty.
 */
internal fun ChunkPropositionResult.withAdditionalGrounding(ids: List<String>): ChunkPropositionResult =
    if (ids.isEmpty()) this
    else when (this) {
        // Only a successful result carries propositions to ground; Failed has nothing to enrich.
        is ChunkPropositionResult.Success -> copy(
            propositions = propositions.map { it.withGroundingNotHeld(ids) },
            revisionResults = revisionResults.map { it.withAdditionalGrounding(ids) },
        )
        is ChunkPropositionResult.Failed -> this
    }

/**
 * Adds grounding to the proposition(s) a [RevisionResult] will persist. Only the proposition
 * sourced from the current text is enriched — a `Contradicted` result's pre-existing `original`
 * (whose confidence is merely reduced) keeps its own provenance unchanged. A proposition that
 * already holds every id is returned as it is.
 */
internal fun RevisionResult.withAdditionalGrounding(ids: List<String>): RevisionResult =
    if (ids.isEmpty()) this
    else when (this) {
        is RevisionResult.New -> copy(proposition = proposition.withGroundingNotHeld(ids))
        is RevisionResult.Merged -> copy(revised = revised.withGroundingNotHeld(ids))
        is RevisionResult.Reinforced -> copy(revised = revised.withGroundingNotHeld(ids))
        is RevisionResult.Contradicted -> copy(new = new.withGroundingNotHeld(ids))
        is RevisionResult.Generalized -> copy(proposition = proposition.withGroundingNotHeld(ids))
    }

/**
 * Adds [ids] to this proposition's grounding when at least one of them is missing. A proposition
 * that holds every id brings no new evidence, so it keeps its revision time and stays equal to
 * the stored copy.
 *
 * @param ids the extra grounding ids
 * @return this proposition when it holds every id, otherwise a copy with the missing ids added
 */
private fun Proposition.withGroundingNotHeld(ids: List<String>): Proposition =
    if (grounding.containsAll(ids)) this else withGrounding(ids)
