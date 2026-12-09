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
package com.embabel.dice.proposition.store

import com.embabel.agent.rag.service.RetrievableIdentifier
import com.embabel.common.ai.model.EmbeddingService
import com.embabel.common.core.types.SimilarityResult
import com.embabel.common.core.types.TextSimilaritySearchRequest
import com.embabel.dice.common.support.diceFileJsonMapper
import com.embabel.dice.proposition.ConsecutiveFailureBreaker
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.ProvenanceScanningSourceRevisionQueries
import com.embabel.dice.proposition.PropositionQuery
import com.embabel.dice.proposition.PropositionReembedReport
import com.embabel.dice.proposition.PropositionRepository
import com.embabel.dice.proposition.PropositionStatus
import com.embabel.dice.proposition.PropositionStoreType
import com.embabel.dice.proposition.reembed
import com.embabel.dice.proposition.startingAt
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.embabel.dice.store.ScopedReads
import org.jetbrains.annotations.ApiStatus
import org.slf4j.LoggerFactory
import tools.jackson.module.kotlin.readValue
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

/**
 * [PropositionRepository] backed by a single JSON file. Propositions persist across restarts:
 * constructing a new instance over the same file reloads everything previously saved.
 *
 * This is a local, single-process reference backend, not a production durability mechanism. A local
 * file does not survive a container or cloud redeploy, and the process may not have permission to
 * write the given path. For durable persistence in a deployed environment use the graph store
 * (Drivine/Neo4j), or point this at durable, writable storage. The [path] and its permissions are
 * the caller's responsibility.
 *
 * The embedding service is optional. When supplied, vector similarity search works; when absent
 * (the default), it returns empty results while plain storage and lookups keep working.
 *
 * @param path the JSON file the store is persisted to and loaded from.
 * @param embeddingService optional embedder; when null, vector paths return empty results.
 * @param keepUnembedded when true, a save whose embed fails stores the proposition without a vector
 * instead of throwing; [embedMissing] embeds it later. False by default: the save then throws and
 * changes nothing.
 */
class JsonFilePropositionRepository @JvmOverloads constructor(
    private val path: Path,
    private val embeddingService: EmbeddingService? = null,
    private val keepUnembedded: Boolean = false,
) : PropositionRepository, ProvenanceScanningSourceRevisionQueries {

    private val logger = LoggerFactory.getLogger(JsonFilePropositionRepository::class.java)

    private val reader = diceFileJsonMapper()

    // The Jackson 2 writer this store has always used, so files keep their bytes and callers'
    // Jackson 2 annotations still apply. It goes away when DICE drops Jackson 2 in 1.0.
    private val writer: ObjectMapper = jacksonObjectMapper().findAndRegisterModules()

    private val propositions = ConcurrentHashMap<String, Proposition>()
    private val embeddings = ConcurrentHashMap<String, FloatArray>()

    /** First id the last [reembedAll] did not attempt; the next call starts there. Not kept in the file. */
    @Volatile
    private var reembedResumeFromId: String? = null

    /**
     * Starts where the last call stopped; see [PropositionRepository.reembedAll]. Saves without
     * `keepUnembedded`, so a failed embed is reported rather than counted as re-embedded.
     */
    override fun reembedAll(): PropositionReembedReport {
        val attempt = reembed(findAll().startingAt(reembedResumeFromId) { it.id }) { store(it, keepUnembedded = false) }
        attempt.resumeFromId?.let { reembedResumeFromId = it }
        return attempt.finish()
    }

    /** First id the last [embedMissing] did not attempt; the next call starts there. Not kept in the file. */
    @Volatile
    private var embedMissingResumeFromId: String? = null

    /**
     * Embeds the propositions with no vector; see [PropositionRepository.embedMissing]. Vectors are
     * not kept in the file, so this writes nothing to it.
     */
    override fun embedMissing(): PropositionReembedReport {
        val embedder = embeddingService ?: return PropositionReembedReport(propositions = 0, indexRecreated = false)
        val attempt = embedWaiting(propositions.values, embeddings, writeLock, embedMissingResumeFromId, embedder, propositions::get)
        attempt.resumeFromId?.let { embedMissingResumeFromId = it }
        return attempt.finish()
    }

    // Serializes the mutate+flush critical section so concurrent writers cannot persist a
    // torn/stale snapshot and so in-memory state can be rolled back if the disk flush fails.
    private val writeLock = Any()

    /**
     * Loads every stored proposition, then embeds each one. Vectors are not persisted, so they are
     * recomputed on every start.
     *
     * A FAILED EMBED DOES NOT STOP THE REPOSITORY STARTING. The proposition is still loaded and
     * served by every non-vector read; it simply has no vector, so vector search does not find it.
     * The failures are logged at WARN with their ids, and a later [embedMissing] or [reembedAll] (or
     * re-saving the proposition) retries them. Refusing to construct over one embedding hiccup would
     * make the whole store unreadable for the sake of one index entry.
     */
    init {
        if (Files.exists(path)) {
            val loaded: List<Proposition> = reader.readValue(path.toFile())
            loaded.forEach { propositions[it.id] = it }
            embeddingService?.let { embedOnLoad(loaded, it) }
            logger.info("Loaded {} proposition(s) from {}", propositions.size, path)
        }
    }

    private fun embedOnLoad(loaded: List<Proposition>, embedder: EmbeddingService) {
        // Stops after repeated failures, so a dead embedder does not hold up startup for one timeout
        // per proposition.
        val failures = mutableListOf<Pair<String, Throwable>>()
        val results = ConsecutiveFailureBreaker().attemptEach(
            loaded,
            onChunk = { chunk ->
                chunk.forEach { (prop, result) -> result?.exceptionOrNull()?.let { failures += prop.id to it } }
            },
        ) { prop -> embedder.embed(prop.text) }
        results.forEach { (prop, result) -> result?.getOrNull()?.let { embeddings[prop.id] = it } }
        val notAttempted = results.count { (_, result) -> result == null }
        if (failures.isEmpty()) return
        logger.warn(
            "{} of {} proposition(s) from {} could not be embedded on load, and {} were not attempted after " +
                "repeated failures; they are stored but absent from vector search until embedMissing embeds " +
                "them. failed ids={}: {}",
            failures.size, loaded.size, path, notAttempted, failures.map { it.first }, failures.first().second.message,
        )
    }

    /**
     * Opens an opt-in read-only view. Each call through it requires a host-supplied spec and budget.
     * The view also implements scoped vector search when this repository has an embedder.
     */
    @ApiStatus.Experimental
    fun scopedReads(): ScopedReads = embeddingService?.let { embedder ->
        LocalScopedReads.withVectors(::scopedSnapshot, embedder::embed, writeLock, embeddings::get)
    } ?: LocalScopedReads(::scopedSnapshot)

    /** Waits for the pending disk write to commit or roll back before taking the scoped snapshot. */
    private fun scopedSnapshot(): Collection<Proposition> =
        synchronized(writeLock) { propositions.values.toList() }

    override val luceneSyntaxNotes: String
        get() = "no lucene support"

    /** Durable across restarts (the file on [path]), so callers branching on persistence see the truth. */
    override val storeType: PropositionStoreType get() = PropositionStoreType.STORED

    /** Vector search only works when an embedder was supplied; otherwise the type claims it but can't. */
    override val supportsVector: Boolean get() = embeddingService != null

    /**
     * Embeds first, then stores and writes the file. With `keepUnembedded`, a failing embedder does
     * not stop the save: the proposition is stored without a vector (a vector of its previous text
     * is dropped) and [embedMissing] embeds it later.
     */
    override fun save(proposition: Proposition): Proposition = store(proposition, keepUnembedded)

    private fun store(proposition: Proposition, keepUnembedded: Boolean): Proposition = synchronized(writeLock) {
        // Embed first, before touching the maps: a failing embedder (remote service down, rate limit)
        // must not leave the in-memory state ahead of disk. Computing the vector up front keeps the
        // whole save all-or-nothing.
        val newEmbedding = embeddingService?.vectorForSave(proposition, keepUnembedded, logger)
        val previous = propositions.put(proposition.id, proposition)
        val previousEmbedding = embeddings[proposition.id]
        if (embeddingService != null) embeddings.recordSaved(proposition, previous?.text, newEmbedding)
        try {
            flush()
        } catch (e: Exception) {
            logger.warn("Flush failed while saving proposition {}; rolling back in-memory state", proposition.id.take(8), e)
            // Keep in-memory state consistent with disk: undo the mutation on flush failure.
            if (previous == null) propositions.remove(proposition.id) else propositions[proposition.id] = previous
            if (previousEmbedding == null) embeddings.remove(proposition.id) else embeddings[proposition.id] = previousEmbedding
            throw e
        }
        proposition
    }

    override fun findById(id: String): Proposition? = propositions[id]

    override fun findByEntity(entityIdentifier: RetrievableIdentifier): List<Proposition> =
        propositions.values.filter { proposition ->
            proposition.mentions.any { it.resolvedId == entityIdentifier.id }
        }

    override fun findSimilarWithScores(
        textSimilaritySearchRequest: TextSimilaritySearchRequest,
    ): List<SimilarityResult<Proposition>> {
        if (propositions.isEmpty()) return emptyList()

        val embedder = embeddingService ?: run {
            logger.debug("Vector search requested but no embedder is configured; returning empty results")
            return emptyList()
        }
        val queryEmbedding = embedder.embed(textSimilaritySearchRequest.query)
        val minSimilarity = textSimilaritySearchRequest.similarityThreshold

        return propositions.values
            .mapNotNull { prop ->
                val propEmbedding = embeddings[prop.id] ?: return@mapNotNull null
                val similarity = cosineSimilarity(queryEmbedding, propEmbedding)
                if (similarity >= minSimilarity) SimilarityResult(match = prop, score = similarity) else null
            }
            .sortedByDescending { it.score }
            .take(textSimilaritySearchRequest.topK)
    }

    override fun findSimilarWithScores(
        textSimilaritySearchRequest: TextSimilaritySearchRequest,
        query: PropositionQuery,
    ): List<SimilarityResult<Proposition>> {
        if (propositions.isEmpty()) return emptyList()

        val embedder = embeddingService ?: run {
            logger.debug("Vector search requested but no embedder is configured; returning empty results")
            return emptyList()
        }
        val queryEmbedding = embedder.embed(textSimilaritySearchRequest.query)
        val minSimilarity = textSimilaritySearchRequest.similarityThreshold

        val candidates = query(query)

        return candidates
            .mapNotNull { prop ->
                val propEmbedding = embeddings[prop.id] ?: return@mapNotNull null
                val similarity = cosineSimilarity(queryEmbedding, propEmbedding)
                if (similarity >= minSimilarity) SimilarityResult(match = prop, score = similarity) else null
            }
            .sortedByDescending { it.score }
            .take(textSimilaritySearchRequest.topK)
    }

    private fun cosineSimilarity(a: FloatArray, b: FloatArray): Double {
        require(a.size == b.size) { "Vectors must have the same dimension" }

        var dotProduct = 0.0
        var normA = 0.0
        var normB = 0.0

        for (i in a.indices) {
            dotProduct += a[i] * b[i]
            normA += a[i] * a[i]
            normB += b[i] * b[i]
        }

        val denominator = kotlin.math.sqrt(normA) * kotlin.math.sqrt(normB)
        return if (denominator == 0.0) 0.0 else dotProduct / denominator
    }

    override fun findByStatus(status: PropositionStatus): List<Proposition> =
        propositions.values.filter { it.status == status }

    override fun findByGrounding(chunkId: String): List<Proposition> =
        propositions.values.filter { chunkId in it.grounding }

    override fun findByMinLevel(minLevel: Int): List<Proposition> =
        propositions.values.filter { it.level >= minLevel }

    override fun findAll(): List<Proposition> = propositions.values.toList()

    override fun delete(id: String): Boolean = synchronized(writeLock) {
        val previous = propositions.remove(id) ?: return@synchronized false
        val previousEmbedding = embeddings.remove(id)
        try {
            flush()
        } catch (e: Exception) {
            logger.warn("Flush failed while deleting proposition {}; rolling back in-memory state", id.take(8), e)
            // Keep in-memory state consistent with disk: restore the removed entry on flush failure.
            propositions[id] = previous
            if (previousEmbedding != null) embeddings[id] = previousEmbedding
            throw e
        }
        true
    }

    override fun count(): Int = propositions.size

    /**
     * Write the full store to a temp file in the target's parent directory, then atomically rename
     * it over the target. The parent directory is created if absent.
     */
    private fun flush() {
        val parent = path.toAbsolutePath().parent
        Files.createDirectories(parent)
        val tmp = Files.createTempFile(parent, "props", ".json")
        try {
            writer.writeValue(tmp.toFile(), propositions.values.toList())
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (e: Exception) {
            // Avoid accumulating orphaned temp files when the write or atomic move fails.
            Files.deleteIfExists(tmp)
            throw e
        }
    }
}
