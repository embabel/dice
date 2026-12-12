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
import com.embabel.agent.rag.model.Retrievable
import com.embabel.agent.rag.service.CoreSearchOperations
import com.embabel.common.core.types.SimilarityResult
import com.embabel.common.core.types.TextSimilaritySearchRequest
import com.embabel.common.util.loggerFor
import com.embabel.dice.provenance.ProvenanceEntry

/**
 * The full proposition repository: combines the base persistence port with every opt-in
 * capability (vector similarity, abstraction-hierarchy traversal, temporal queries) and bridges
 * to the RAG search contract via [CoreSearchOperations].
 *
 * Each capability lives in its own fragment interface, so a consumer that only needs basic
 * store-and-retrieve can depend on [PropositionStore] directly. This interface is for callers
 * that need the complete surface.
 *
 * Only [Proposition] is supported as a retrievable type for vector and text search.
 */
interface PropositionRepository :
    PropositionStore,
    VectorSearchCapable,
    GraphTraversalCapable,
    TemporalQueryCapable,
    CoreSearchOperations {

    /**
     * Which backend provides this repository. Implementations override to advertise their kind;
     * used to select/flip between in-memory and persistent backends.
     */
    val storeType: PropositionStoreType
        get() = PropositionStoreType.IN_MEMORY

    override fun supportsType(type: String): Boolean {
        return type == Proposition::class.java.simpleName
    }

    /**
     * Resolves the diamond: both [PropositionStore] and [VectorSearchCapable] declare [query].
     * This explicitly routes to the base store's implementation; concrete stores can still
     * override for backend-level filtering.
     */
    override fun query(query: PropositionQuery): List<Proposition> =
        super<PropositionStore>.query(query)

    /**
     * Query propositions, optionally guaranteeing loaded provenance. With `withProvenance = true`
     * every result has its [Proposition.provenanceEntries] populated (at extra read cost); the default
     * delegates to the lean [query]. See the provenance read contract on [PropositionStore.findAll].
     */
    fun query(query: PropositionQuery, withProvenance: Boolean): List<Proposition> = query(query)

    /**
     * Get all propositions, optionally guaranteeing loaded provenance. With `withProvenance = true`
     * every result has its [Proposition.provenanceEntries] populated (at extra read cost); the default
     * delegates to the lean [findAll] — fine for backends that always carry provenance (e.g. in-memory).
     */
    fun findAll(withProvenance: Boolean): List<Proposition> = findAll()

    // ========================================================================
    // Administrative operations - bulk re-embed and coarse deletion
    //
    // Default implementations are expressed over the read/write primitives
    // on the store fragment, so every backend (including in-memory) honours
    // them. Persistent backends should override for a single round-trip.
    // ========================================================================

    /**
     * Re-embed every stored proposition with the currently-configured embedding service, and leave
     * this backend's own vector index agreeing with the result.
     *
     * The default re-saves each proposition, which re-embeds it for any backend that embeds on
     * save; for backends that do not own embeddings (e.g. in-memory) it is a harmless rewrite. A
     * backend with no index of its own has nothing further to do, which is why reconciliation
     * belongs in the override rather than here.
     *
     * A BACKEND THAT OWNS AN INDEX MUST RECONCILE IT. A change of embedding model may make the
     * vector wider or narrower, and either way an index created at the previous shape no longer
     * describes what is stored. Leaving that to the caller is what this contract used to do, and
     * it put the one workable order — drop, re-embed, remake — in every host's hands to rediscover
     * and get wrong.
     *
     * ONE FAILURE DOES NOT STOP THE RUN. Every proposition is attempted until the failure breaker
     * trips; a failure (an embedding service that rejects one text, a rate limit) is recorded and
     * the loop continues, so the store is not left split between two models at whatever point the
     * first failure happened. When any failed or were not attempted,
     * [PropositionReembedIncompleteException] is thrown AFTER the run, naming them.
     *
     * THE NEXT CALL CAN START WHERE THIS ONE STOPPED. A block of rejected propositions longer than
     * the breaker's probes skips the same ids on every run, because each run uses a fresh breaker
     * and the same order. The in-memory, JSON and Drivine stores remember the first id a run did not
     * attempt and start the next call there, wrapping around so the earlier ones are retried too.
     * The position is a field on the repository instance and is not kept across a restart. A run
     * that attempts every proposition leaves it where it was, so a later call does not start over at
     * the front of the block. This default has no state to keep, so it always starts at the front.
     *
     * @return what was re-embedded, and whether the index had to be recreated to match
     * @throws PropositionReembedIncompleteException when one or more propositions could not be
     * re-embedded; everything else was
     */
    fun reembedAll(): PropositionReembedReport = reembed(findAll(), ::save).finish()

    /**
     * Embed the propositions this store holds without a vector, and only those, leaving every
     * vector already stored alone.
     *
     * A proposition can be stored without a vector when a store built to keep it saved it while
     * the embedding service failed (the in-memory, JSON and Drivine stores take a
     * `keepUnembedded` flag), when a [reembedAll] could not embed it, or when the JSON store could
     * not embed it on load. Such a proposition is found by every read except vector search. Call
     * this once the embedding service works again: unlike [reembedAll] it costs one call per
     * waiting proposition, not one per stored proposition. A second call with nothing waiting
     * embeds nothing.
     *
     * Failures are handled as [reembedAll] handles them: each is recorded and the run goes on
     * until [ConsecutiveFailureBreaker] trips, so a dead service costs a few calls, and
     * [PropositionReembedIncompleteException] is thrown after the run, naming the propositions
     * still waiting. They keep waiting for the next call. A proposition whose text changed while
     * this ran is left for the save that changed it.
     *
     * The default embeds nothing: a store that embeds as it saves and never keeps a proposition
     * without its vector has nothing waiting. A store that can keep one overrides this.
     *
     * @return how many propositions were embedded; [PropositionReembedReport.indexRecreated] is
     * always false, since no stored vector changes shape
     * @throws PropositionReembedIncompleteException when some waiting propositions could not be
     * embedded; the others were
     */
    fun embedMissing(): PropositionReembedReport = PropositionReembedReport(propositions = 0, indexRecreated = false)

    /**
     * Delete every proposition.
     * @return number deleted
     */
    fun clearAll(): Int {
        val all = findAll()
        all.forEach { delete(it.id) }
        return all.size
    }

    /**
     * Delete all propositions in the given context.
     * @return number deleted
     */
    fun clearByContext(contextId: String): Int {
        val matches = findByContextIdValue(contextId)
        matches.forEach { delete(it.id) }
        return matches.size
    }

    /**
     * Delete all propositions whose context id starts with the given prefix.
     * @return number deleted
     */
    fun clearByContextPrefix(contextIdPrefix: String): Int {
        val matches = findAll().filter { it.contextIdValue.startsWith(contextIdPrefix) }
        matches.forEach { delete(it.id) }
        return matches.size
    }

    // ========================================================================
    // Provenance management - explicit control over a proposition's evidence
    //
    // [PropositionStore.save] is append-only for provenance: it never drops entries it didn't
    // load (the safe default for simple paths and bulk re-saves). Use these methods when you
    // need to read, add to, or authoritatively replace a proposition's provenance. Defaults are
    // expressed over the read/write primitives; persistent backends override where save differs.
    // ========================================================================

    /**
     * The provenance entries of a proposition, or an empty list if it has none or does not exist.
     */
    override fun provenanceOf(propositionId: String): List<ProvenanceEntry> =
        super<PropositionStore>.provenanceOf(propositionId)

    /**
     * Append provenance to a proposition (deduplicated); never removes existing entries.
     *
     * @return the updated proposition, or null if no proposition with that id exists.
     */
    override fun addProvenance(propositionId: String, entries: List<ProvenanceEntry>): Proposition? =
        super<PropositionStore>.addProvenance(propositionId, entries)

    /**
     * Authoritatively set a proposition's provenance to exactly [entries], removing any not listed.
     *
     * @return the updated proposition, or null if no proposition with that id exists.
     */
    override fun setProvenance(propositionId: String, entries: List<ProvenanceEntry>): Proposition? =
        super<PropositionStore>.setProvenance(propositionId, entries)

    /**
     * Remove all provenance from a proposition.
     *
     * @return the updated proposition, or null if no proposition with that id exists.
     */
    override fun clearProvenance(propositionId: String): Proposition? =
        setProvenance(propositionId, emptyList())

    // RAG VectorSearch bridge — only Proposition is supported
    @Suppress("UNCHECKED_CAST")
    override fun <T : Retrievable> vectorSearch(
        request: TextSimilaritySearchRequest,
        clazz: Class<T>,
    ): List<SimilarityResult<T>> {
        if (clazz != Proposition::class.java) {
            loggerFor<PropositionRepository>().warn(
                "PropositionRepository only supports Proposition, not {}",
                clazz.simpleName
            )
            return emptyList()
        }
        return findSimilarWithScores(request) as List<SimilarityResult<T>>
    }

    // RAG TextSearch bridge — falls back to vector search; no separate full-text index by default
    @Suppress("UNCHECKED_CAST")
    override fun <T : Retrievable> textSearch(
        request: TextSimilaritySearchRequest,
        clazz: Class<T>,
    ): List<SimilarityResult<T>> {
        if (clazz != Proposition::class.java) {
            loggerFor<PropositionRepository>().warn(
                "PropositionRepository only supports Proposition, not {}",
                clazz.simpleName
            )
            return emptyList()
        }
        // Delegates to vector search by default; override in stores with a real full-text index.
        // Metadata filtering is not supported here.
        return findSimilarWithScores(request) as List<SimilarityResult<T>>
    }
}

/**
 * One [PropositionRepository.reembedAll] pass over [propositions], in the order given.
 *
 * [ReembedAttempt.resumeFromId] is the first proposition this pass did not attempt, or null when it
 * attempted every one.
 */
internal fun reembed(propositions: List<Proposition>, save: (Proposition) -> Unit): ReembedAttempt {
    val failures = linkedMapOf<String, Throwable>()
    val results = ConsecutiveFailureBreaker().attemptEach(
        propositions,
        onChunk = { chunk ->
            chunk.forEach { (proposition, result) -> result?.exceptionOrNull()?.let { failures[proposition.id] = it } }
        },
    ) { proposition -> save(proposition) }
    val notAttempted = results.filter { (_, result) -> result == null }.map { (proposition, _) -> proposition.id }
    return ReembedAttempt(
        report = PropositionReembedReport(
            propositions = propositions.size - failures.size - notAttempted.size,
            indexRecreated = false,
        ),
        failures = failures,
        notAttempted = notAttempted,
    )
}

/** Where [reembed] stopped, and the report or the exception for that pass. */
internal class ReembedAttempt(
    private val report: PropositionReembedReport,
    private val failures: Map<String, Throwable>,
    private val notAttempted: List<String>,
) {
    /** The first id this pass did not attempt, or null when every proposition was attempted. */
    val resumeFromId: String? = notAttempted.firstOrNull()

    fun finish(): PropositionReembedReport {
        if (failures.isNotEmpty() || notAttempted.isNotEmpty()) {
            throw PropositionReembedIncompleteException.of(report, failures, notAttempted)
        }
        return report
    }
}

/** The same propositions, starting at [id] and wrapping around. Unknown or leading [id] leaves the list as it is. */
internal fun <T> List<T>.startingAt(id: String?, idOf: (T) -> String): List<T> {
    if (id == null) return this
    val index = indexOfFirst { idOf(it) == id }
    if (index <= 0) return this
    return drop(index) + take(index)
}
