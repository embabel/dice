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
package com.embabel.dice.storage

import com.embabel.agent.core.ContextId
import com.embabel.agent.rag.service.Cluster
import com.embabel.agent.rag.service.RetrievableIdentifier
import com.embabel.common.ai.model.EmbeddingService
import com.embabel.common.core.types.SimilarityResult
import com.embabel.common.core.types.TextSimilaritySearchRequest
import com.embabel.common.core.types.ZeroToOne
import com.embabel.dice.audit.AuditAccessTouch
import com.embabel.dice.audit.AuditCanonicalLookup
import com.embabel.dice.common.DiceMetadataKeys
import com.embabel.dice.proposition.ConsecutiveFailureBreaker
import com.embabel.dice.proposition.PropositionReembedIncompleteException
import com.embabel.dice.proposition.PropositionReembedReport
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.PropositionQuery
import com.embabel.dice.proposition.PropositionQuery.OrderBy
import com.embabel.dice.proposition.PropositionRepository
import com.embabel.dice.proposition.ProvenanceSubtractionCapable
import com.embabel.dice.proposition.GraphQueryCapable
import com.embabel.dice.proposition.PropositionStatus
import com.embabel.dice.proposition.SourceRevisionQueryCapable
import com.embabel.dice.proposition.PropositionStoreType
import com.embabel.dice.provenance.ProvenanceEntry
import com.embabel.dice.provenance.SourceLocator
import com.embabel.dice.provenance.SourceRevisionRef
import com.embabel.dice.query.graph.GraphNeighborhood
import com.embabel.dice.query.graph.GraphPath
import com.embabel.dice.query.graph.PropositionLineage
import com.embabel.dice.query.graph.RelatedEntity
import com.embabel.dice.storage.model.*
import org.drivine.schema.SimilarityFunction
import org.drivine.schema.VectorIndexSpec
import org.drivine.schema.UniquenessConstraintSpec
import org.drivine.schema.EnsureResult
import org.drivine.StaleObjectException
import org.drivine.connection.DatabaseType
import org.drivine.manager.*
import org.drivine.model.Stamps
import org.drivine.query.CypherStatement
import org.drivine.query.QueryLoader
import org.drivine.query.QuerySpecification
import org.drivine.query.dsl.*
import com.embabel.dice.store.ScopedReads
import org.jetbrains.annotations.ApiStatus
import org.slf4j.LoggerFactory
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.interceptor.TransactionAspectSupport
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant

/**
 * The three source-provenance queries, kept together so they stay in step with each other.
 *
 * Each names the tenant first and then checks for a matching `DERIVED_FROM` edge. On a store with an
 * index on `Proposition.contextId` — the range index `dice-storage-autoconfigure` ships — that is
 * also how they run: the plan seeks that index to produce `p`, and only that tenant's propositions
 * reach the relationship expansion. With no such index the leaf becomes a label scan and the tenant
 * predicate is applied as a filter, so the expansion sees every proposition in the store. The
 * `(contextId, text)` dedup constraint does not stand in for the range index, because Neo4j will not
 * use a composite index for a predicate on only its first property.
 *
 * There is deliberately no `USING INDEX` hint. Neo4j resolves hints at planning time and fails the
 * whole query when the named index is absent, and `dice-storage`'s schema is adopter-supplied, so a
 * host wiring this repository by hand may have neither index. A hint would turn a missing index from
 * a slower plan into a hard runtime failure for every source query.
 *
 * `DrivinePropositionStoreIntegrationTest` EXPLAINs each of these statements as the repository binds
 * it and asserts both plan shapes, so the paragraph above is a measurement rather than a claim.
 */
internal object SourceProvenanceQueryStatements {

    val bySourceKey = """
        MATCH (p:Proposition {contextId: ${'$'}contextId})
        WHERE EXISTS {
            MATCH (p)-[:DERIVED_FROM]->(:Source {key: ${'$'}sourceKey})
        }
        RETURN p.id AS id
    """.trimIndent()

    val bySourceRevision = """
        MATCH (p:Proposition {contextId: ${'$'}contextId})
        WHERE EXISTS {
            MATCH (p)-[r:DERIVED_FROM]->(:Source {key: ${'$'}sourceKey})
            WHERE r.sourceRevision = ${'$'}sourceRevision
        }
        RETURN p.id AS id
    """.trimIndent()

    val revisionlessBySourceKey = """
        MATCH (p:Proposition {contextId: ${'$'}contextId})
        WHERE EXISTS {
            MATCH (p)-[r:DERIVED_FROM]->(:Source {key: ${'$'}sourceKey})
            WHERE r.sourceRevision IS NULL
        }
        RETURN p.id AS id
    """.trimIndent()
}

/**
 * Graph-backed [PropositionRepository] over Drivine / Neo4j.
 *
 * Filtering, ordering, limiting, vector search, and entity (`HAS_MENTION`) predicates all push into
 * the database via the high-level [StatelessGraphObjectManager] DSL — no whole-store scans. A few operations the
 * DSL can't express drop to hand-written Cypher: the [findClusters] correlation, the cascade-aware bulk
 * clear (`queries/clear_propositions.cypher`), the dedup lookup, and the batch re-embed.
 *
 * Embeddings are derived from [Proposition.embeddableValue] and owned here, not by the model mapper.
 *
 * **v1 notes:**
 * - [findClusters] runs as a single correlated Cypher statement (one round trip) rather than the
 *   interface default's vector query per candidate.
 * - Detached re-saves with changed mentions may leave orphan Mention nodes (load-then-save avoids it).
 *
 * A proposition stored without an `embedding` (see `keepUnembedded`, and [reembedAll]'s failures) is
 * absent from the vector index, which covers only nodes that carry the property, so vector search
 * and [findClusters] never return it. Every other read finds it.
 */
@Transactional
class DrivinePropositionRepository @JvmOverloads constructor(
    private val graphObjectManager: StatelessGraphObjectManager,
    private val persistenceManager: PersistenceManager,
    private val embeddingService: EmbeddingService,
    transactionManager: PlatformTransactionManager,
    /**
     * Name of the Neo4j vector index backing `Proposition.embedding`, used by the hand-written
     * [findClusters] Cypher. Defaults to the canonical [VECTOR_INDEX]; overridable only for tests.
     */
    private val vectorIndexName: String = VECTOR_INDEX,
    /**
     * When true, a save whose embed fails stores the proposition without a vector instead of
     * throwing, and [embedMissing] embeds it later. A vector of the text it replaced is dropped; a
     * vector of the same text is kept, since it still answers for it. False by default: the save
     * then throws and writes nothing.
     */
    private val keepUnembedded: Boolean = false,
) : PropositionRepository, GraphQueryCapable, SourceRevisionQueryCapable, ProvenanceSubtractionCapable {

    private val logger = LoggerFactory.getLogger(DrivinePropositionRepository::class.java)
    private val newWorldOccurrence = Any()
    private val readSnapshot = PropositionReadSnapshot(persistenceManager, transactionManager)

    @Volatile
    private var worldProgressionEnabled = false

    /**
     * Runs the dedup find-then-insert as one programmatic transaction (see [save]).
     *
     * Set to [TransactionDefinition.PROPAGATION_REQUIRES_NEW], overriding `TransactionTemplate`'s own
     * default of `PROPAGATION_REQUIRED`: this class also carries a class-level [Transactional], so an
     * external call to [save] already has an ambient transaction by the time this template runs. A
     * `REQUIRED` template would join that ambient transaction, and the actual commit would then
     * happen only when the *outer* transaction commits — after `save`'s `synchronized` block has
     * already released the stripe lock — which is exactly the window [save]'s own KDoc says cannot
     * exist. `REQUIRES_NEW` suspends whatever ambient transaction is open and commits this one
     * independently before `execute` returns, restoring that guarantee regardless of how [save] is
     * called. It also keeps the constraint-violation recovery block usable: a `RuntimeException`
     * thrown while participating in the ambient transaction marks it rollback-only, and a further
     * `REQUIRED` use of this template would fail immediately with `UnexpectedRollbackException`,
     * skipping the recovery read entirely; `REQUIRES_NEW` starts a fresh transaction unaffected by
     * the doomed ambient one.
     */
    private val txTemplate = TransactionTemplate(transactionManager).apply {
        propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
    }

    /**
     * Striped locks for save-time exact-text dedup. Bounded (no per-key leak): a proposition's
     * `(contextId|text)` maps to one stripe, so two threads minting the same fact serialise on the
     * same monitor and the find-then-insert is effectively atomic within this JVM.
     */
    private val dedupLocks: Array<Any> = Array(DEDUP_STRIPES) { Any() }

    /**
     * Opens a read-only view with scoped selection, ranking and budget checks. The view opens
     * its SQLite read transaction when it runs a query.
     */
    @ApiStatus.Experimental
    @Transactional(propagation = Propagation.SUPPORTS, readOnly = true)
    fun scopedReads(): ScopedReads = DrivineScopedReads(persistenceManager, readSnapshot)

    /**
     * True on SQLite, where a transaction holds the file's write lock from its first statement until
     * it ends, and no other transaction can write meanwhile. So inside a caller's transaction:
     * - A save takes no stripe. It already runs alone, and taking the stripe as well could deadlock:
     *   the caller's transaction would hold the write lock and wait for the stripe, while a
     *   standalone save held the stripe and waited for the write lock.
     * - [touchAccessed] joins the caller's transaction. One of its own could not commit before the
     *   caller's ends, and the caller is waiting for it.
     */
    private val callerTransactionHoldsWriteLock: Boolean by lazy { persistenceManager.type == DatabaseType.SQLITE }

    /**
     * Whether this thread is in a transaction of the graph's own, and so on SQLite holds the file's
     * write lock. A transaction of another manager holds nothing of the graph's.
     */
    private fun inGraphWriteTransaction(): Boolean =
        callerTransactionHoldsWriteLock && persistenceManager.hasCurrentDrivineTransaction()

    override val storeType: PropositionStoreType get() = PropositionStoreType.STORED

    override val luceneSyntaxNotes: String get() = "no lucene support"

    /**
     * Save with exact-text dedup. Parallel chunk extraction mints the same fact as two propositions
     * with identical `(contextId, text)` but different ids; a bare MERGE-by-id persists both, leaving
     * duplicate rows. The stripe lock is held across the transaction COMMIT — the find-then-insert
     * runs inside [txTemplate], which commits before the lock is released — so a concurrent sibling
     * on the same stripe cannot read pre-commit and slip a duplicate past the existence check.
     * On SQLite a save inside a caller's Drivine transaction takes no stripe: that transaction
     * already holds the file's write lock, which does the same job.
     *
     * Propositions with blank text have nothing to dedup on and are persisted directly.
     *
     * An update to an id already stored always writes to that id — it never redirects to a same-text
     * sibling. If a foreign sibling turns out to be ACTIVE too (only reachable without the
     * `(contextId, text)` constraint), that's a live duplicate this method won't silently create by
     * redirecting, but won't collapse either — it logs a WARN naming both ids for the dedup sweep.
     *
     * Two transaction shapes, because recovery from a uniqueness race needs a transaction the race
     * did not already poison:
     * - **A caller's transaction is active**: this joins it and stays inside it. A uniqueness
     *   violation marks that transaction rollback-only, and no write of ours could commit in it
     *   afterwards, so the violation propagates to the caller untouched — the same behaviour as
     *   before evidence union existed. Recovery is the caller's to retry. Opening a nested
     *   transaction to sneak a write out would break the atomicity the caller asked for.
     * - **No caller transaction**: `SUPPORTS` keeps the proxy from opening one, so [txTemplate] owns
     *   the attempted insert, and after that transaction rolls back the recovery runs in a fresh
     *   one and can commit.
     */
    @Transactional(propagation = Propagation.SUPPORTS)
    override fun save(proposition: Proposition): Proposition {
        val graphWrite = inGraphWriteTransaction()
        return if (graphWrite || TransactionSynchronizationManager.isActualTransactionActive()) {
            saveInCallerTransaction(proposition, graphWrite)
        } else {
            saveInOwnedTransaction(proposition)
        }
    }

    private fun saveInCallerTransaction(proposition: Proposition, graphWrite: Boolean): Proposition {
        val text = proposition.text
        if (text.isBlank()) {
            return doPersist(proposition)
        }
        val contextId = proposition.contextId.value
        if (graphWrite) {
            return findOrPersist(proposition, contextId, text)
        }
        return synchronized(lockFor(contextId, text)) {
            // A uniqueness race has already aborted the caller's transaction by the time we could
            // react, so recovery cannot commit here. Preserve atomicity and let it propagate.
            findOrPersist(proposition, contextId, text)
        }
    }

    private fun saveInOwnedTransaction(proposition: Proposition): Proposition {
        val text = proposition.text
        if (text.isBlank()) {
            return txTemplate.execute { doPersist(proposition) }!!
        }
        val contextId = proposition.contextId.value
        return synchronized(lockFor(contextId, text)) {
            try {
                txTemplate.execute { findOrPersist(proposition, contextId, text) }!!
            } catch (e: RuntimeException) {
                // Neo4jErrors tells this cross-instance race apart from a real failure by the
                // driver's own status code, not by the exception's message.
                if (!Neo4jErrors.isUniquenessViolation(e)) throw e
                // Cross-instance race: another writer inserted the same (contextId, text) and the DB
                // (contextId, text) uniqueness constraint rejected ours. The dupe now exists — reuse
                // it, in a transaction of its own so the failed attempt cannot roll this back.
                logger.debug("Dedup constraint hit for context {} — reusing existing: '{}'", contextId, text)
                txTemplate.execute { recoverDuplicate(proposition) } ?: throw e
            }
        }
    }

    private fun findOrPersist(proposition: Proposition, contextId: String, text: String): Proposition {
        val existingId = findDuplicateId(proposition)
        val existing = existingId?.let(::findById)
        val isUpdate = existsById(proposition.id)
        // A same-text sibling only collapses a brand-new insert (parallel writers minting one fact as
        // two ids). An in-place update — reinforce, status change, dedup fold — must write to its own
        // node, never redirect to the sibling and drop the update. The (contextId, text) constraint
        // normally makes a foreign sibling impossible, so this only bites when it's absent; genuine
        // inserts skip it.
        return if (existing != null && !isUpdate) {
            logger.debug(
                "Dedup: proposition already present as {} in context {} — reusing: '{}'",
                existingId, contextId, text,
            )
            mergeDeduplicatedProvenance(existing, proposition.provenanceEntries)
        } else {
            // An update lands on its own node even when a same-text sibling exists. If that sibling is
            // also ACTIVE, this mints a second live copy of the same fact (only reachable without the
            // (contextId, text) constraint) — we still write to the caller's id, but flag the pair so
            // the dedup sweep or an operator can collapse them. A non-ACTIVE sibling stays quiet.
            if (existing != null && existing.status == PropositionStatus.ACTIVE &&
                proposition.status == PropositionStatus.ACTIVE
            ) {
                logger.warn(
                    "Update to proposition {} in context {} leaves an ACTIVE same-text sibling {} unmerged — " +
                        "dedup sweep should collapse them: '{}'",
                    proposition.id, contextId, existingId, text,
                )
            }
            doPersist(proposition)
        }
    }

    /**
     * Re-find the winner after a cross-instance uniqueness race and union the losing writer's
     * evidence into it. The relationship MERGE is keyed by evidence identity, so a retry is a no-op.
     */
    private fun recoverDuplicate(proposition: Proposition): Proposition? {
        val winnerId = findDuplicateId(proposition) ?: return null
        val winner = findById(winnerId) ?: return null
        return mergeDeduplicatedProvenance(winner, proposition.provenanceEntries)
    }

    /**
     * Union evidence from a deduplicated insert into its winner.
     *
     * Without this, a second extraction that produced identical text over a newer revision of the
     * source would be answered with the existing proposition and its evidence dropped on the floor,
     * so the newer revision would never be queryable. A genuinely new entry is a metadata change and
     * advances `lastTouched`; an exact replay finds nothing novel and stays a no-op.
     */
    private fun mergeDeduplicatedProvenance(
        winner: Proposition,
        incomingEntries: List<ProvenanceEntry>,
    ): Proposition {
        // Every incoming entry, whatever the novelty check goes on to say about it. "Already held"
        // means data-class equality, a locator's equality is its key, and a key can be ambiguous — a
        // connector id containing a colon produces the same key as a different (connectorId,
        // externalId) split. So an entry can compare equal to a stored one while naming a
        // structurally different source, and the novelty check is exactly what would drop it. Nothing
        // downstream sees such an entry either: it is filtered out of the write. Reads only, and once
        // per distinct source key, so an exact replay still writes nothing.
        validateSourceIdentities(incomingEntries)
        val knownEntries = winner.provenanceEntries.toHashSet()
        val novelEntries = incomingEntries.filterNot(knownEntries::contains)
        if (novelEntries.isEmpty()) return winner
        // Straight to the write: everything incoming was checked above, and the winner's own entries
        // riding along in the revised winner came out of the graph, so they have nothing left to
        // disagree with. Going through doPersist would re-read every source key this batch names.
        // The winner is loaded again for its stamp, so the write is refused, and tried again on what
        // is there, when another writer changed the winner in between.
        val revisedWinner = reviseChecked(winner.id) { current ->
            val held = current.provenanceEntries.toHashSet()
            val novel = incomingEntries.filterNot(held::contains)
            if (novel.isEmpty()) current else current.withProvenanceEntries(novel)
        }
            // The winner was deleted in between: make it again, as an unchecked save does.
            ?: return persistValidated(winner.withProvenanceEntries(novelEntries))
        persistBeyondNode(revisedWinner)
        return findById(winner.id) ?: revisedWinner
    }

    /**
     * Preflight for a batch of incoming evidence: no two entries may claim one source key with
     * different structure, and none may disagree with the `:Source` already stored under its key.
     *
     * This is an ordering guarantee, not the guarantee. It runs before the first write of the
     * operation it guards, so an ordinary rejected batch leaves the graph exactly as it found it, and
     * so the dedup no-op path — which writes nothing and would otherwise reach no check at all — has
     * something to reject a colliding locator with. What makes the check *sound* is the identity
     * comparison inside [upsertSource], which happens under the `MERGE` rather than before it: two
     * writers introducing the same key with different structure can both read an empty store here.
     */
    private fun validateSourceIdentities(entries: List<ProvenanceEntry>) {
        entries.map { PropositionGraphMapper.toDerivedFrom(it).source }
            .groupBy(SourceNode::key)
            .forEach { (key, sources) ->
                // Every entry grouped under this key claims to describe the same source, so any one
                // of them can stand for the whole group: the first is checked against the rest, then
                // against whatever the graph already holds under the key.
                val first = sources.first()
                require(sources.all { sourceIdentitiesAgree(it, first) }) {
                    "Source key collision for '$key': this write carries two structurally different " +
                        "locators under one source key"
                }
                val stored = storedSourceIdentity(key) ?: return@forEach
                require(sourceIdentityMatches(stored, first)) {
                    "Source key collision for '$key': stored source identity differs from incoming locator"
                }
            }
    }

    private fun sourceIdentitiesAgree(a: SourceNode, b: SourceNode): Boolean =
        a.kind == b.kind &&
            a.uri == b.uri &&
            a.path == b.path &&
            a.contentHash == b.contentHash &&
            a.connectorId == b.connectorId &&
            a.externalId == b.externalId

    @Suppress("UNCHECKED_CAST")
    private fun storedSourceIdentity(sourceKey: String): Map<String, Any?>? =
        (persistenceManager.query(
            cypherQuery(
                """
                MATCH (s:Source {key: ${'$'}sourceKey})
                RETURN {
                    kind: s.kind,
                    uri: s.uri,
                    path: s.path,
                    contentHash: s.contentHash,
                    connectorId: s.connectorId,
                    externalId: s.externalId
                } AS row
                """.trimIndent()
            ).bind(mapOf("sourceKey" to sourceKey))
        ) as List<Map<String, Any?>>).singleOrNull()

    private fun sourceIdentityMatches(stored: Map<String, Any?>, source: SourceNode): Boolean =
        stored["kind"] == source.kind &&
            stored["uri"] == source.uri &&
            stored["path"] == source.path &&
            stored["contentHash"] == source.contentHash &&
            stored["connectorId"] == source.connectorId &&
            stored["externalId"] == source.externalId

    /**
     * Preflight the proposition's evidence for source-identity conflicts, then write it. A rejected
     * write changes nothing.
     */
    private fun doPersist(proposition: Proposition): Proposition {
        validateSourceIdentities(proposition.provenanceEntries)
        return persistValidated(proposition)
    }

    /**
     * The write half of [doPersist], for a caller that has already preflighted the evidence it is
     * introducing. The dedup merge is the one such caller: it validates its whole incoming batch
     * before the novelty check, so what arrives here is that batch's novel entries plus the winner's
     * own, which came out of the graph and have nothing left to disagree with. Going back through
     * [doPersist] would re-read every source key the batch names, a second time, for nothing.
     *
     * Two writes with different ownership:
     * - **Node + mentions** via the lean [PropositionView] with [REPLACE_MENTIONS]: authoritative, so a
     *   changed mention set is reconciled and stale Mention nodes are cleaned. Provenance is *not* in
     *   this view, so existing `DERIVED_FROM` edges are left intact.
     * - **Provenance** via raw Cypher keyed by the whole evidence tuple: additive and idempotent, and
     *   it keeps parallel revisions apart. Relationship-fragment mapping identifies an edge by its
     *   two endpoints, so one proposition citing one source at two revisions would store a single
     *   row and lose a revision. Authoritative replacement is the job of [setProvenance].
     */
    private fun persistValidated(proposition: Proposition): Proposition {
        saveNode(proposition)
        return persistBeyondNode(proposition)
    }

    /**
     * The node-and-mentions write. With the [stamp] the node carried when [proposition] was loaded,
     * it throws [StaleObjectException] and writes nothing if the node, or any relationship of it,
     * changed since. Without one it is not checked.
     */
    private fun saveNode(
        proposition: Proposition,
        stamp: String? = null,
        embedding: List<Float>? = embeddingFor(proposition),
    ) {
        graphObjectManager.save(PropositionGraphMapper.toView(proposition, embedding, stamp), REPLACE_MENTIONS)
    }

    /** What a save writes outside the view, after [saveNode]: stale metadata keys and evidence. */
    private fun persistBeyondNode(proposition: Proposition): Proposition {
        dropMetadataKeysNotIn(proposition)
        appendProvenance(proposition.id, proposition.provenanceEntries)
        return proposition
    }

    /**
     * Load the proposition, apply [revise], and save the node and its mentions, checked against the
     * stamp the load returned. When another writer changed the node in between, the save is refused
     * and the whole of it is done again on what is there now, [STALE_SAVE_ATTEMPTS] times in all.
     *
     * The text is embedded once. A later attempt reuses the vector while the text is the same, so
     * the time between its load and its save is not spent on the embedding service again.
     *
     * @return the revised proposition as saved, or null when there is no such proposition, which
     *   includes one that was deleted between the load and the save
     * @throws StaleObjectException when the last attempt is refused too, and when the engine itself
     *   turned the save away
     */
    private fun reviseChecked(
        id: String,
        attemptsLeft: Int = STALE_SAVE_ATTEMPTS,
        embedded: EmbeddedText? = null,
        revise: (Proposition) -> Proposition,
    ): Proposition? {
        val loaded = loadStamped(id) ?: return null
        val revised = revise(loaded.proposition)
        val embedding = embedded?.takeIf { it.text == revised.text }
            ?: EmbeddedText(revised.text, embeddingFor(revised))
        return try {
            saveNode(revised, loaded.stamp, embedding.vector)
            revised
        } catch (stale: StaleObjectException) {
            // Nothing is left to revise: the answer is the one a load that found no node gives.
            if (stale.deleted) return null
            // With a cause, the engine turned the save away and the transaction has failed: loading
            // again here cannot help.
            if (attemptsLeft <= 1 || stale.cause != null) throw stale
            logger.debug("Proposition {} changed after it was loaded; loading it again: {}", id, stale.message)
            reviseChecked(id, attemptsLeft - 1, embedding, revise)
        }
    }

    /** The vector the embedding service gave for [text]; null for a blank text, which has none. */
    private data class EmbeddedText(val text: String, val vector: List<Float>?)

    /** A proposition as the store held it, and the stamp its node carried then. */
    private data class StampedProposition(val proposition: Proposition, val stamp: String?)

    private fun loadStamped(id: String): StampedProposition? = readSnapshot.read {
        graphObjectManager.load<PropositionView>(id)?.let { view ->
            StampedProposition(
                withRawProvenance(persistenceManager.readPropositions(listOf(view))).single(),
                view.proposition.stamp,
            )
        }
    }

    /**
     * A saved proposition's metadata map is the whole map, the same way its status and text are the
     * whole value. Drivine spreads the bag over `metadata.<key>` node properties and only ever adds
     * or overwrites, so a key the caller took out of the map (a released quarantine's
     * `previousStatus` and reason, say) stayed on the node. This removes every `metadata.*`
     * property the saved map no longer carries.
     *
     * The store reads back only the stale keys, and they are set to null, which removes them. Cypher
     * only removes a property it can name, and the names here come from data, so the removal goes
     * through a map rather than `REMOVE n[k]`, which Neo4j alone accepts. Nothing is written, and
     * the stamp is left alone, when no key is stale.
     *
     * @param proposition the proposition just saved, whose metadata map is the one to keep
     */
    private fun dropMetadataKeysNotIn(proposition: Proposition) {
        val kept = proposition.metadata.keys.map { "metadata.$it" }
        val stale = persistenceManager.query(
            cypherQuery(
                "MATCH (p:Proposition {id: ${'$'}id}) UNWIND keys(p) AS key " +
                    "WITH key WHERE key STARTS WITH 'metadata.' AND NOT key IN ${'$'}kept RETURN key",
            )
                .bind(mapOf("id" to proposition.id, "kept" to kept))
                .transform(String::class.java),
        )
        if (stale.isEmpty()) return
        persistenceManager.execute(
            cypherQuery("MATCH (p:Proposition {id: ${'$'}id}) SET p += ${'$'}removed, ${Stamps.setClause("p")}")
                .bind(mapOf("id" to proposition.id, "removed" to stale.associateWith { null })),
        )
    }

    private fun embeddingFor(proposition: Proposition): List<Float>? {
        val text = proposition.text.takeIf { it.isNotBlank() } ?: return null
        if (!keepUnembedded) return embeddingService.embed(text).toList()
        return try {
            embeddingService.embed(text).toList()
        } catch (e: Exception) {
            if (e is InterruptedException) {
                Thread.currentThread().interrupt()
                throw e
            }
            logger.warn(
                "Could not embed proposition {}; it is stored without a vector until embedMissing embeds it: {}",
                proposition.id,
                e.toString(),
            )
            val kept = storedEmbeddingOfSameText(proposition)
            if (kept == null) removeEmbedding(proposition.id)
            kept
        }
    }

    /**
     * The vector already stored for [proposition], when the node holds the same text: it still
     * answers for that text, so a save that could not embed keeps it rather than writing none.
     */
    private fun storedEmbeddingOfSameText(proposition: Proposition): List<Float>? =
        graphObjectManager.load<PropositionView>(proposition.id)?.proposition
            ?.takeIf { it.text == proposition.text }
            ?.embedding

    /**
     * Removes the vector of the text a save is replacing. The node write leaves a property it is
     * given no value for as it was, so without this the old text's vector would stay and answer
     * searches for words the proposition no longer says, and [embedMissing] would never see it as
     * waiting. The stamp is left alone: the save that follows sets it, and a checked save compares it.
     */
    private fun removeEmbedding(id: String) {
        persistenceManager.execute(
            cypherQuery("MATCH (p:Proposition {id: ${'$'}id}) REMOVE p.embedding").bind(mapOf("id" to id)),
        )
    }

    /** Append evidence, one MERGE per entry keyed by its storage identity. */
    private fun appendProvenance(propositionId: String, entries: List<ProvenanceEntry>) {
        entries.map(PropositionGraphMapper::toDerivedFrom).forEach { edge ->
            val entryKey = requireNotNull(edge.entryKey) { "Provenance entryKey must be computed before persistence" }
            val params = provenanceParameters(propositionId, entryKey, edge)
            upsertSource(edge.source, params)
            if (edge.sourceRevision == null && adoptExactLegacyEdge(params)) return@forEach
            persistenceManager.execute(
                cypherQuery(
                    """
                    MATCH (p:Proposition {id: ${'$'}propositionId})
                    MATCH (s:Source {key: ${'$'}sourceKey})
                    MERGE (p)-[r:DERIVED_FROM {entryKey: ${'$'}entryKey}]->(s)
                    SET r.sourceRevision = ${'$'}sourceRevision,
                        r.chunkId = ${'$'}chunkId,
                        r.startOffset = ${'$'}startOffset,
                        r.endOffset = ${'$'}endOffset,
                        r.contentHash = ${'$'}contentHash,
                        r.display = ${'$'}display,
                        ${Stamps.linksClause("p")}
                    """.trimIndent()
                ).bind(params),
            )
        }
    }

    /**
     * Upsert the shared `:Source` node and reject a key collision — the check that actually makes
     * source identity safe, because it reads the node the `MERGE` settled on rather than the store as
     * it looked beforehand.
     *
     * The preflight in [validateSourceIdentities] cannot stand alone: two writers introducing one key
     * with different structure, or one batch carrying both, can each see no stored `:Source` and both
     * pass. Here the `MERGE` serialises on the `:Source(key)` uniqueness constraint, `ON CREATE SET`
     * leaves an existing node's identity alone, and the returned row is therefore whichever identity
     * won — so the loser compares against the winner's and fails.
     *
     * Every property here is set once, on create, `display` included, so a reader of the bare node
     * still sees a label. The `:Source` node is global: one locator key is one node across every
     * context that cites it, so a label set here is shared, not owned by any one writer. The label a
     * writer actually supplied travels on that writer's own `DERIVED_FROM` edge (see
     * `appendProvenance`), and provenance reads take `display` from the edge, not the node, so no
     * context ever sees another context's label.
     */
    @Suppress("UNCHECKED_CAST")
    private fun upsertSource(source: SourceNode, params: Map<String, Any?>) {
        val stored = (persistenceManager.query(
            cypherQuery(
                """
                MERGE (s:Source {key: ${'$'}sourceKey})
                ON CREATE SET s.kind = ${'$'}sourceKind,
                              s.uri = ${'$'}sourceUri,
                              s.path = ${'$'}sourcePath,
                              s.contentHash = ${'$'}sourceContentHash,
                              s.connectorId = ${'$'}connectorId,
                              s.externalId = ${'$'}externalId,
                              s.display = ${'$'}sourceDisplay
                RETURN {
                    kind: s.kind,
                    uri: s.uri,
                    path: s.path,
                    contentHash: s.contentHash,
                    connectorId: s.connectorId,
                    externalId: s.externalId
                } AS row
                """.trimIndent()
            ).bind(params)
        ) as List<Map<String, Any?>>).single()
        require(sourceIdentityMatches(stored, source)) {
            "Source key collision for '${source.key}': stored source identity differs from incoming locator"
        }
    }

    /**
     * Claim an edge written before `entryKey` existed. Only an exactly equal revisionless entry may
     * adopt one: revisioned evidence has no way to know which revision the legacy edge recorded, so
     * it writes its own row instead.
     */
    private fun adoptExactLegacyEdge(params: Map<String, Any?>): Boolean {
        val adopted = persistenceManager.maybeGetOne(
            cypherQuery(
                """
                MATCH (p:Proposition {id: ${'$'}propositionId})-[r:DERIVED_FROM]->(s:Source {key: ${'$'}sourceKey})
                WHERE r.entryKey IS NULL
                  AND r.sourceRevision IS NULL
                  AND ((r.chunkId IS NULL AND ${'$'}chunkId IS NULL) OR r.chunkId = ${'$'}chunkId)
                  AND ((r.startOffset IS NULL AND ${'$'}startOffset IS NULL) OR r.startOffset = ${'$'}startOffset)
                  AND ((r.endOffset IS NULL AND ${'$'}endOffset IS NULL) OR r.endOffset = ${'$'}endOffset)
                  AND ((r.contentHash IS NULL AND ${'$'}contentHash IS NULL) OR r.contentHash = ${'$'}contentHash)
                WITH p, r LIMIT 1
                SET r.entryKey = ${'$'}entryKey,
                    r.display = ${'$'}display,
                    ${Stamps.linksClause("p")}
                RETURN count(r) AS adopted
                """.trimIndent()
            ).bind(params).transform(Long::class.java)
        ) ?: 0L
        return adopted > 0
    }

    /**
     * Authoritative provenance replace (unlike the append-only [save]). Wanted evidence is upserted
     * first, edges outside [entries] are deleted by their storage identity, and only globally
     * unreferenced `:Source` nodes are pruned. [clearProvenance] funnels here with an empty list.
     */
    @Transactional
    override fun setProvenance(propositionId: String, entries: List<ProvenanceEntry>): Proposition? {
        if (!existsById(propositionId)) return null
        validateSourceIdentities(entries)
        val updated = reviseChecked(propositionId) { it.withProvenance(entries) } ?: return null
        replaceProvenance(propositionId, entries)
        return updated
    }

    /**
     * Take a whole fold off the proposition in one statement, without reading it first.
     *
     * This is how the store honours [ProvenanceSubtractionCapable]: naming what stays would mean
     * reading the entries, filtering, and replacing, and evidence another writer adds in between
     * would be replaced away. Naming what goes closes that window. One statement deletes the named
     * `DERIVED_FROM` edges by their own identity, prunes only the sources those edges pointed at,
     * and rewrites the `grounding` and `sourceIds` lists with the named members taken out, and Neo4j
     * runs all of it as one transaction, so the read and the write the contract talks about land
     * together. A `save` after the evidence subtraction would write the survivor's evidence back
     * from a copy taken before it, which is exactly the window this statement is here to close.
     * Nothing else on the node is touched, and a proposition another writer has already deleted
     * matches nothing and stays deleted.
     *
     * Two ref forms, matching the evidence-key contract. A minted key is compared against the
     * edge's `entryKey`, so it removes one entry. A bare locator key predates revisions and matches
     * revisionless evidence for that source only, which is why the second predicate requires a null
     * `sourceRevision`; it also reaches edges written before `entryKey` existed. A ref carrying the
     * codec's prefix but an unknown version matches no stored key, so it removes nothing.
     *
     * The revision clocks move only when something actually came off, so a subtraction that names
     * nothing the proposition holds leaves it exactly as it was.
     *
     * @return the proposition as the subtraction left it, or null when this store has no proposition
     *   with that id. Both branches answer from a fresh read, so a deleted id answers null whether
     *   or not anything was named. Collector undo reads that null as the survivor having been
     *   deleted while it was working and stops there, so the meaning is load-bearing;
     *   `subtractProvenance answers null for a proposition that is not there` pins it.
     */
    @Transactional
    override fun subtractFoldedEvidence(
        propositionId: String,
        provenanceRefs: List<String>,
        grounding: Collection<String>,
        sourceIds: Collection<String>,
    ): Proposition? {
        if (provenanceRefs.isEmpty() && grounding.isEmpty() && sourceIds.isEmpty()) return findById(propositionId)
        val (encodedRefs, legacyKeys) = provenanceRefs.partition { it.startsWith(EVIDENCE_KEY_PREFIX) }
        persistenceManager.execute(
            cypherQuery(
                """
                MATCH (p:Proposition {id: ${'$'}propositionId})
                OPTIONAL MATCH (p)-[r:DERIVED_FROM]->(s:Source)
                WHERE (r.entryKey IS NOT NULL AND r.entryKey IN ${'$'}encodedRefs)
                   OR (r.sourceRevision IS NULL AND s.key IN ${'$'}legacyKeys)
                WITH p, collect(DISTINCT s) AS touched, collect(r) AS doomed
                WITH p, touched, doomed,
                     coalesce(p.grounding, []) AS oldGrounding,
                     coalesce(p.sourceIds, []) AS oldSourceIds
                WITH p, touched, doomed, oldGrounding, oldSourceIds,
                     [g IN oldGrounding WHERE NOT g IN ${'$'}grounding] AS keptGrounding,
                     [sid IN oldSourceIds WHERE NOT sid IN ${'$'}sourceIds] AS keptSourceIds
                WITH p, touched, doomed, keptGrounding, keptSourceIds,
                     (size(doomed) > 0
                        OR size(keptGrounding) < size(oldGrounding)
                        OR size(keptSourceIds) < size(oldSourceIds)) AS changed
                FOREACH (rel IN doomed | DELETE rel)
                FOREACH (orphan IN [src IN touched WHERE NOT (src)--()] | DELETE orphan)
                SET p.grounding = keptGrounding,
                    p.sourceIds = keptSourceIds,
                    p.metadataRevised = CASE WHEN changed THEN ${'$'}now ELSE p.metadataRevised END,
                    p.lastTouched = CASE WHEN changed THEN ${'$'}now ELSE p.lastTouched END
                FOREACH (_ IN CASE WHEN changed THEN [1] ELSE [] END | SET ${Stamps.setClause("p")})
                FOREACH (_ IN CASE WHEN size(doomed) > 0 THEN [1] ELSE [] END | SET ${Stamps.linksClause("p")})
                """.trimIndent()
            ).bind(
                mapOf(
                    "propositionId" to propositionId,
                    "encodedRefs" to encodedRefs,
                    "legacyKeys" to legacyKeys,
                    "grounding" to grounding.toList(),
                    "sourceIds" to sourceIds.toList(),
                    "now" to Instant.now(),
                ),
            ),
        )
        return findById(propositionId)
    }

    /**
     * Drop the edges this replacement no longer wants, then prune only the sources those edges
     * pointed at.
     *
     * The prune is scoped for the same reason `clear_propositions.cypher` scopes its own: a
     * store-wide sweep would delete orphaned sources that have nothing to do with this call. It also
     * requires a source to have no relationships at all, so a `:Source` that some later feature
     * attaches another edge type to is left alone instead of deleted or erroring the write.
     */
    private fun replaceProvenance(propositionId: String, entries: List<ProvenanceEntry>) {
        appendProvenance(propositionId, entries)
        val entryKeys = entries.map(::provenanceStorageEntryKey)
        persistenceManager.execute(
            cypherQuery(
                """
                MATCH (p:Proposition {id: ${'$'}propositionId})-[r:DERIVED_FROM]->(s:Source)
                WHERE r.entryKey IS NULL OR NOT r.entryKey IN ${'$'}entryKeys
                WITH p, collect(DISTINCT s) AS touched, collect(r) AS doomed
                FOREACH (rel IN doomed | DELETE rel)
                FOREACH (orphan IN [src IN touched WHERE NOT (src)--()] | DELETE orphan)
                SET ${Stamps.linksClause("p")}
                """.trimIndent()
            ).bind(mapOf("propositionId" to propositionId, "entryKeys" to entryKeys)),
        )
    }

    private fun provenanceParameters(
        propositionId: String,
        entryKey: String,
        edge: DerivedFrom,
    ): Map<String, Any?> = mapOf(
        "propositionId" to propositionId,
        "entryKey" to entryKey,
        "sourceKey" to edge.source.key,
        "sourceKind" to edge.source.kind,
        "sourceDisplay" to edge.source.display,
        "display" to edge.display,
        "sourceUri" to edge.source.uri,
        "sourcePath" to edge.source.path,
        "sourceContentHash" to edge.source.contentHash,
        "connectorId" to edge.source.connectorId,
        "externalId" to edge.source.externalId,
        "sourceRevision" to edge.sourceRevision,
        "chunkId" to edge.chunkId,
        "startOffset" to edge.startOffset,
        "endOffset" to edge.endOffset,
        "contentHash" to edge.contentHash,
    )

    /** Supplies canonical lookup and joined access refresh to the opted-in audit wrapper. */
    @org.jetbrains.annotations.ApiStatus.Experimental
    fun auditCanonicalLookup(): AuditCanonicalLookup = object : AuditCanonicalLookup, AuditAccessTouch {
        override fun findAuditCanonicalId(input: Proposition): String? =
            if (input.text.isBlank()) null else findDuplicateId(input)

        override fun touchAccessedInWrite(contextId: String, propositionIds: Collection<String>) =
            refreshAccess(propositionIds, contextId)
    }

    private fun findDuplicateId(input: Proposition): String? {
        if (TransactionSynchronizationManager.getResource(newWorldOccurrence) == input.id) {
            return null
        }
        return findExactTextId(input, input.id, "")
    }

    @Transactional(readOnly = true)
    internal fun findActiveExactTextId(input: Proposition, excludeId: String): String? =
        findExactTextId(input, excludeId, " AND p.status = 'ACTIVE'")

    private fun findExactTextId(input: Proposition, excludeId: String, statusPredicate: String): String? {
        // ACTIVE sorts first. Attach new evidence to the current occurrence when text has returned.
        val order = if (worldProgressionEnabled) "p.status, p.id" else "p.id"
        return persistenceManager.maybeGetOne(
            cypherQuery(
                "MATCH (p:Proposition {contextId: \$contextId}) " +
                    "WHERE p.text = \$text AND p.id <> \$excludeId$statusPredicate " +
                    "RETURN p.id AS id ORDER BY $order LIMIT 1"
            )
                .bind(mapOf("contextId" to input.contextId.value, "text" to input.text, "excludeId" to excludeId))
                .transform(String::class.java)
        )
    }

    @Transactional(propagation = Propagation.NEVER)
    internal fun prepareWorldProgression(audit: DrivineAuditLogStore) {
        require(callerTransactionHoldsWriteLock && audit.uses(persistenceManager, txTemplate.transactionManager)) {
            "World progression requires a SQLite repository and durable audit on the same transaction manager"
        }
        val constraints = persistenceManager.constraints
        check(constraints.find(UniquenessConstraintSpec("Proposition", "id")) != null) {
            "World progression requires a unique Proposition id"
        }
        val legacy = UniquenessConstraintSpec("Proposition", listOf("contextId", "text"))
        if (constraints.find(legacy) != null) constraints.drop(legacy)
        check(constraints.find(legacy) == null) { "Could not remove the legacy exact-text constraint" }
        worldProgressionEnabled = true
    }

    /**
     * Bypass text dedup for one authorized insertion. The audit canonical lookup shares this
     * scope, so it records a creation even if the text already exists in history.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    internal fun <T> withNewWorldOccurrence(id: String, action: () -> T): T {
        check(worldProgressionEnabled && inGraphWriteTransaction())
        TransactionSynchronizationManager.bindResource(newWorldOccurrence, id)
        try {
            return action()
        } finally {
            TransactionSynchronizationManager.unbindResource(newWorldOccurrence)
        }
    }

    /** Resolve the authorized context before loading claim content and provenance. */
    @Transactional(readOnly = true)
    internal fun findWorldOccurrence(contextId: String, id: String): Proposition? =
        persistenceManager.maybeGetOne(
            cypherQuery("MATCH (p:Proposition {contextId: \$contextId, id: \$id}) RETURN p.id AS id LIMIT 1")
                .bind(mapOf("contextId" to contextId, "id" to id))
                .transform(String::class.java)
        )?.let(::findById)

    /** True if a proposition with this exact id is already stored, so a [save] is an update, not an insert. */
    private fun existsById(id: String): Boolean =
        persistenceManager.maybeGetOne(
            cypherQuery("MATCH (p:Proposition {id: \$id}) RETURN p.id AS id LIMIT 1")
                .bind(mapOf("id" to id))
                .transform(String::class.java)
        ) != null

    private fun lockFor(contextId: String, text: String): Any =
        dedupLocks[Math.floorMod("$contextId $text".hashCode(), DEDUP_STRIPES)]

    @Transactional(readOnly = true)
    override fun findById(id: String): Proposition? = loadStamped(id)?.proposition

    @Transactional(readOnly = true)
    override fun findAll(): List<Proposition> =
        readPropositions {
            // Only hydrate real DICE propositions. A foreign or half-written `:Proposition` node
            // (label collision, or a stub missing `contextId`) fails Drivine hydration of the WHOLE
            // query because `contextId` is non-nullable — which otherwise 500s every full scan
            // (decay sweep, re-embed). Every proposition this store writes has a `contextId`, so this
            // guard excludes only non-propositions; it matches `findByContextId`'s implicit assumption.
            where { proposition.contextId.isNotNull() }
        }

    @Transactional(readOnly = true)
    override fun findByEntity(entityIdentifier: RetrievableIdentifier): List<Proposition> =
        readPropositions {
            where { mentions.any { resolvedId eq entityIdentifier.id } }
        }

    @Transactional(readOnly = true)
    override fun findByStatus(status: PropositionStatus): List<Proposition> =
        readPropositions {
            where { proposition.status eq status.name }
        }

    @Transactional(readOnly = true)
    override fun findByMinLevel(minLevel: Int): List<Proposition> =
        readPropositions {
            where { proposition.level gte minLevel }
        }

    @Transactional(readOnly = true)
    override fun findByContextId(contextId: ContextId): List<Proposition> =
        readPropositions {
            where { proposition.contextId eq contextId.value }
        }

    // ---- Source provenance queries ----
    //
    // This backend's context read is lean: it carries no provenance at all. That is exactly why
    // SourceRevisionQueryCapable declares these finders abstract, and why this store has to earn the
    // capability by pushing each predicate into Cypher. Implementations sit on the plain-String
    // variant because that is the one every typed call also routes through.

    @Transactional(readOnly = true)
    override fun findBySourceKey(contextIdValue: String, sourceKey: String): List<Proposition> =
        executeSourceQuery(
            SourceProvenanceQueryStatements.bySourceKey,
            mapOf("contextId" to contextIdValue, "sourceKey" to sourceKey),
        )

    @Transactional(readOnly = true)
    override fun findBySourceRevision(
        contextIdValue: String,
        ref: SourceRevisionRef,
    ): List<Proposition> =
        executeSourceQuery(
            SourceProvenanceQueryStatements.bySourceRevision,
            mapOf(
                "contextId" to contextIdValue,
                "sourceKey" to ref.sourceKey,
                "sourceRevision" to ref.sourceRevision,
            ),
        )

    @Transactional(readOnly = true)
    override fun findRevisionlessBySourceLocator(
        contextIdValue: String,
        locator: SourceLocator,
    ): List<Proposition> =
        executeSourceQuery(
            SourceProvenanceQueryStatements.revisionlessBySourceKey,
            mapOf("contextId" to contextIdValue, "sourceKey" to locator.key()),
        )

    /**
     * Run one source query, then load the matched ids back with every provenance row attached.
     */
    @Suppress("UNCHECKED_CAST")
    private fun executeSourceQuery(statement: String, params: Map<String, Any>): List<Proposition> = readSnapshot.read {
        val ids = persistenceManager.query(
            cypherQuery(statement).bind(params)
        ) as List<String>
        val byId = hydrate(ids)
        enrichWithProvenance(ids.distinct().mapNotNull { byId[it] })
    }

    @Transactional(readOnly = true)
    override fun findByGrounding(chunkId: String): List<Proposition> =
        readPropositions { where { proposition.grounding hasItem chunkId } }

    /**
     * Abstractions of a proposition, pushed down: the default in [GraphTraversalCapable] scans the
     * whole store, so match on the stored `sourceIds` list directly — `WHERE $propositionId IN
     * p.sourceIds`, the same shape as [findByGrounding].
     */
    @Transactional(readOnly = true)
    override fun findAbstractionsOf(propositionId: String): List<Proposition> =
        readPropositions { where { proposition.sourceIds hasItem propositionId } }

    @Transactional(readOnly = true)
    override fun query(query: PropositionQuery): List<Proposition> {
        val liveDecay = needsLiveDecay(query)
        val results = when {
            liveDecay -> queryWithLiveDecay(query)
            else -> readPropositions {
                where { applyFilters(query, includeEffectiveConfidence = true) }
                orderBy { applyOrder(query.orderBy) }
                query.limit?.let { limit(it) }
            }
        }
        logger.debug("query returned {} proposition(s) (liveDecay={}, limit={})", results.size, liveDecay, query.limit)
        return results
    }

    @Transactional(readOnly = true)
    override fun query(query: PropositionQuery, withProvenance: Boolean): List<Proposition> = readSnapshot.read {
        val lean = query(query)
        if (withProvenance) enrichWithProvenance(lean) else lean
    }

    @Transactional(readOnly = true)
    override fun findAll(withProvenance: Boolean): List<Proposition> =
        if (!withProvenance) findAll() else readSnapshot.read { withRawProvenance(findAll()) }

    /**
     * The materialised `effectiveConfidence` (computed with the default `k`,
     * `Proposition.DEFAULT_DECAY_K`, as of the last sweep) only matches a
     * query that uses those defaults. When [PropositionQuery.decayK] or
     * [PropositionQuery.effectiveConfidenceAsOf] is non-default AND effective confidence actually drives
     * the query, fall back to live computation — see [queryWithLiveDecay].
     */
    private fun needsLiveDecay(query: PropositionQuery): Boolean =
        (query.decayK != DEFAULT_DECAY_K || query.effectiveConfidenceAsOf != null) &&
            (query.minEffectiveConfidence != null || query.belowEffectiveConfidence != null ||
                query.orderBy == OrderBy.EFFECTIVE_CONFIDENCE_DESC)

    /**
     * Push every *non-decay* filter into the DB, then apply `effectiveConfidenceAt(asOf, decayK)` as the
     * effective-confidence filter/sort in memory over that bounded candidate set — matching the
     * in-memory backend exactly for non-default `decayK`/`asOf`. The limit is applied last so it
     * truncates the decayed result, not the candidate set.
     */
    private fun queryWithLiveDecay(query: PropositionQuery): List<Proposition> {
        val candidates = readPropositions {
            where { applyFilters(query, includeEffectiveConfidence = false) }
            if (query.orderBy != OrderBy.EFFECTIVE_CONFIDENCE_DESC) orderBy { applyOrder(query.orderBy) }
        }

        val asOf = query.effectiveConfidenceAsOf ?: Instant.now()
        var seq = candidates.asSequence()
        query.minEffectiveConfidence?.let { threshold ->
            seq = seq.filter { it.effectiveConfidenceAt(asOf, query.decayK) >= threshold }
        }
        query.belowEffectiveConfidence?.let { threshold ->
            seq = seq.filter { it.effectiveConfidenceAt(asOf, query.decayK) < threshold }
        }
        val ordered = if (query.orderBy == OrderBy.EFFECTIVE_CONFIDENCE_DESC) {
            seq.sortedByDescending { it.effectiveConfidenceAt(asOf, query.decayK) }
        } else {
            seq
        }
        val list = ordered.toList()
        return query.limit?.let { list.take(it) } ?: list
    }

    /** Add provenance to a lean result set in one batch query, preserving order. */
    private fun enrichWithProvenance(lean: List<Proposition>): List<Proposition> = withRawProvenance(lean)

    /**
     * Read every `DERIVED_FROM` row for these propositions as raw Cypher.
     *
     * The demonstrated problem is on the write side: relationship-fragment mapping identifies an edge
     * by its endpoints, so saving one proposition with two revisions of one source stored a single
     * row. Reverting the write path to that mapping drops the edge count from two to one, which is
     * what `one proposition holding two revisions of one source keeps both` pins.
     *
     * Reading through the object view was *not* shown to lose parallel edges — that same test passed
     * against a view-based `findAll(withProvenance = true)`. The raw read is here so every provenance
     * read goes through one path with one set of guarantees, rather than leaving some reads on a
     * mapping whose behaviour on parallel edges nothing pins.
     */
    @Suppress("UNCHECKED_CAST")
    private fun withRawProvenance(lean: List<Proposition>): List<Proposition> {
        if (lean.isEmpty()) return lean
        val rows = persistenceManager.query(
            cypherQuery(
                """
                MATCH (p:Proposition)-[r:DERIVED_FROM]->(s:Source)
                WHERE p.id IN ${'$'}ids
                RETURN {
                    propositionId: p.id,
                    chunkId: r.chunkId,
                    startOffset: r.startOffset,
                    endOffset: r.endOffset,
                    contentHash: r.contentHash,
                    sourceRevision: r.sourceRevision,
                    sourceKey: s.key,
                    sourceKind: s.kind,
                    sourceDisplay: s.display,
                    display: r.display,
                    sourceUri: s.uri,
                    sourcePath: s.path,
                    sourceContentHash: s.contentHash,
                    connectorId: s.connectorId,
                    externalId: s.externalId
                } AS row
                """.trimIndent()
            ).bind(mapOf("ids" to lean.map { it.id }))
        ) as List<Map<String, Any?>>
        val byId = rows.groupBy { it["propositionId"] as String }
        return lean.map { proposition ->
            proposition.copy(provenanceEntries = byId[proposition.id].orEmpty().map(::toProvenanceEntry))
        }
    }

    private fun toProvenanceEntry(row: Map<String, Any?>): ProvenanceEntry =
        PropositionGraphMapper.toProvenanceEntry(
            DerivedFrom(
                source = SourceNode(
                    key = row["sourceKey"] as String,
                    kind = row["sourceKind"] as String,
                    display = row["sourceDisplay"] as? String,
                    uri = row["sourceUri"] as? String,
                    path = row["sourcePath"] as? String,
                    contentHash = row["sourceContentHash"] as? String,
                    connectorId = row["connectorId"] as? String,
                    externalId = row["externalId"] as? String,
                ),
                chunkId = row["chunkId"] as? String,
                startOffset = (row["startOffset"] as? Number)?.toInt(),
                endOffset = (row["endOffset"] as? Number)?.toInt(),
                contentHash = row["contentHash"] as? String,
                sourceRevision = row["sourceRevision"] as? String,
                display = row["display"] as? String,
            ),
        )

    /** Shared `where { }` filter block (PropositionView DSL); reused by query and the filtered-vector path. */
    context(builder: WhereBuilder<PropositionViewQueryDsl>)
    private fun applyFilters(query: PropositionQuery, includeEffectiveConfidence: Boolean) {
        query.contextId?.let { proposition.contextId eq it.value }
        query.statuses?.takeIf { it.isNotEmpty() }?.let { statuses ->
            proposition.status inList statuses.map { it.name }
        }
        query.minLevel?.let { proposition.level gte it }
        query.maxLevel?.let { proposition.level lte it }
        query.createdAfter?.let { proposition.created gte it }
        query.createdBefore?.let { proposition.created lte it }
        query.revisedAfter?.let { proposition.lastTouched gte it }
        query.revisedBefore?.let { proposition.lastTouched lte it }
        query.accessedAfter?.let { proposition.lastAccessed gte it }
        query.accessedBefore?.let { proposition.lastAccessed lte it }
        query.minConfidence?.let { proposition.confidence gte it }
        query.minImportance?.let { proposition.importance gte it }
        query.minReinforceCount?.let { proposition.reinforceCount gte it }
        if (includeEffectiveConfidence) {
            query.minEffectiveConfidence?.let { proposition.effectiveConfidence gte it }
            query.belowEffectiveConfidence?.let { proposition.effectiveConfidence lt it }
        }
        query.minTrustScore?.let { threshold ->
            // Fail-open, matching the in-memory backend's passesMinTrust: an unscored proposition (no
            // cached trust property) passes the gate, so the predicate is "missing OR >= threshold".
            // Trust rides the @PropertyBag, stored flat as `metadata.<key>`, so it pushes into the DB.
            anyOf {
                proposition.metadata.key(DiceMetadataKeys.TRUST_SCORE).isNull()
                proposition.metadata.key(DiceMetadataKeys.TRUST_SCORE) gte threshold
            }
        }
        // One equality per entry, all ANDed. A stored value of another type never equals the String,
        // the same as the in-memory matcher.
        query.metadataEquals?.forEach { (key, value) ->
            // The graph query language reads an escape such as \u0060 inside a property name as the
            // character it spells, so a key holding a backslash could match a different key. Refuse it.
            require('\\' !in key) { "metadataEquals key '$key' holds a backslash, which this store cannot match exactly" }
            proposition.metadata.key(key) eq value
        }
        query.entityId?.let { id -> mentions.any { resolvedId eq id } }
        query.anyEntityIds?.let { ids -> mentions.any { resolvedId inList ids } }
        query.allEntityIds?.forEach { id -> mentions.any { resolvedId eq id } }
    }

    context(builder: OrderBuilder<PropositionViewQueryDsl>)
    private fun applyOrder(orderBy: OrderBy) {
        when (orderBy) {
            // Cypher ranks null above every value, so a never-materialised confidence is placed last.
            OrderBy.EFFECTIVE_CONFIDENCE_DESC -> proposition.effectiveConfidence.desc().nullsLast()
            OrderBy.CREATED_DESC -> proposition.created.desc()
            OrderBy.REVISED_DESC -> proposition.lastTouched.desc()
            OrderBy.LAST_ACCESSED_DESC -> proposition.lastAccessed.desc()
            OrderBy.REINFORCE_COUNT_DESC -> proposition.reinforceCount.desc()
            OrderBy.IMPORTANCE_DESC -> proposition.importance.desc()
            OrderBy.NONE -> Unit
        }
    }

    @Transactional(readOnly = true)
    override fun findSimilarWithScores(
        textSimilaritySearchRequest: TextSimilaritySearchRequest,
    ): List<SimilarityResult<Proposition>> {
        val vector = embeddingService.embed(textSimilaritySearchRequest.query).toList()
        val rawThreshold = textSimilaritySearchRequest.similarityThreshold.takeIf { it > 0.0 }
        val engineThreshold = rawThreshold?.let(::toEngineScore)
        val results = readScoredPropositions {
            graphObjectManager.loadNearest<PropositionView>(vector, textSimilaritySearchRequest.topK, engineThreshold)
        }
        logger.debug("findSimilarWithScores: {} hit(s) (topK={}, threshold={})", results.size, textSimilaritySearchRequest.topK, rawThreshold)
        return results
    }

    @Transactional(readOnly = true)
    override fun findSimilarWithScores(
        textSimilaritySearchRequest: TextSimilaritySearchRequest,
        query: PropositionQuery,
    ): List<SimilarityResult<Proposition>> {
        // Non-default decay can't push onto the materialised column; the interface default
        // (vector ∩ query()) routes the filter through query()'s live-decay fallback.
        if (needsLiveDecay(query)) {
            return readSnapshot.read {
                super<PropositionRepository>.findSimilarWithScores(textSimilaritySearchRequest, query)
            }
        }
        val vector = embeddingService.embed(textSimilaritySearchRequest.query).toList()
        val threshold = textSimilaritySearchRequest.similarityThreshold.takeIf { it > 0.0 }?.let(::toEngineScore)
        return readScoredPropositions {
            graphObjectManager.loadNearest<PropositionView>(vector, textSimilaritySearchRequest.topK, threshold) {
                where { applyFilters(query, includeEffectiveConfidence = true) }
            }
        }
    }

    /**
     * Single correlated statement: select candidates DB-side via [query], then within that set run
     * the vector index once per seed using the seed's own embedding, keeping `seed.id < m.id` so each
     * pair appears once. No N+1 round trips; membership and dedup stay server-side.
     *
     * [similarityThreshold] is raw cosine — a candidate pair is admitted at cosine >= threshold, same
     * scale as [findSimilarWithScores]. Older deployments that tuned a threshold against Neo4j's raw
     * `(1 + cosine) / 2` index score (before this method converted back to cosine) admitted down to
     * cosine `2*t - 1` for a stored `t`; that threshold now means something stricter and should be
     * retuned.
     *
     * SQLite has no vector index procedure to call. There Drivine measures every pair of the
     * candidates itself, exactly, and each anchor keeps its [topK] nearest among the candidates with
     * a later id, as the in-memory store pairs them. That reads every pair above the threshold, so
     * its cost and memory grow with the square of the number of candidates.
     */
    @Transactional(readOnly = true)
    override fun findClusters(
        similarityThreshold: ZeroToOne,
        topK: Int,
        query: PropositionQuery,
    ): List<Cluster<Proposition>> = readSnapshot.read {
        val candidates = query(query)
        if (candidates.size < 2) return@read emptyList()
        val byId = candidates.associateBy { it.id }
        val ids = candidates.map { it.id }

        val rows = if (persistenceManager.type == DatabaseType.SQLITE) {
            nearestLaterPairs(ids, similarityThreshold, topK)
        } else {
            nearestPairsByIndex(ids, similarityThreshold, topK)
        }

        val clusters = rows
            .groupBy { it["anchorId"] as String }
            .mapNotNull { (anchorId, group) ->
                val anchor = byId[anchorId] ?: return@mapNotNull null
                val similar = group
                    .sortedByDescending { (it["score"] as Number).toDouble() }
                    .take(topK)
                    .mapNotNull { row ->
                        byId[row["otherId"] as String]?.let { other ->
                            SimilarityResult(match = other, score = (row["score"] as Number).toDouble())
                        }
                    }
                if (similar.isNotEmpty()) Cluster(anchor = anchor, similar = similar) else null
            }
            .sortedByDescending { it.similar.size }
        logger.debug(
            "findClusters: {} candidate(s) -> {} cluster(s) (threshold={}, topK={})",
            candidates.size, clusters.size, similarityThreshold, topK,
        )
        clusters
    }

    /** Each candidate's nearest others among [ids], one row per pair with the smaller id as the anchor, through Neo4j's vector index. */
    private fun nearestPairsByIndex(ids: List<String>, similarityThreshold: ZeroToOne, topK: Int): List<Map<String, Any>> {
        // A COSINE index scores as (1 + cosine) / 2 (see toRawCosine below); the `cosine` binding here
        // converts back to raw cosine so the gate and the returned score are both cosine, as the
        // in-memory store returns. COSINE-only: a EUCLIDEAN index normalizes differently.
        @Suppress("UNCHECKED_CAST")
        return persistenceManager.query(
            cypherQuery(
                    """
                    UNWIND ${'$'}ids AS sid
                    MATCH (seed:Proposition {id: sid}) WHERE seed.embedding IS NOT NULL
                    CALL db.index.vector.queryNodes('$vectorIndexName', ${'$'}k, seed.embedding) YIELD node AS m, score
                    WITH sid, m, 2.0 * score - 1.0 AS cosine
                    WHERE m.id IN ${'$'}ids AND sid < m.id AND cosine >= ${'$'}threshold
                    RETURN { anchorId: sid, otherId: m.id, score: cosine } AS row
                    """.trimIndent()
                )
                .bind(mapOf("ids" to ids, "k" to topK + 1, "threshold" to similarityThreshold))
        ) as List<Map<String, Any>>
    }

    /** On SQLite, each anchor's [topK] nearest among the candidates with a later id, measured by Drivine. */
    private fun nearestLaterPairs(ids: List<String>, similarityThreshold: ZeroToOne, topK: Int): List<Map<String, Any>> =
        graphObjectManager.loadNearestAmong(PropositionView::class.java, ids, ids.size, toEngineScore(similarityThreshold))
            .flatMap { (anchorId, near) ->
                near.filter { it.value > anchorId }
                    .take(topK)
                    .map { mapOf("anchorId" to anchorId, "otherId" to it.value, "score" to toRawCosine(it.score)) }
            }

    /**
     * A Neo4j COSINE vector index reports `(1 + cosine) / 2`, not raw cosine — this converts an
     * engine score back to the raw cosine every score in this repository's public API uses (matching
     * the in-memory store). Paired with [toEngineScore]. COSINE-only: a EUCLIDEAN index normalizes
     * differently.
     */
    private fun toRawCosine(engineScore: Double): Double = 2.0 * engineScore - 1.0

    /**
     * Converts a raw-cosine similarity threshold to the engine-normalized scale Drivine's
     * `loadNearest` gates on, so a caller-supplied threshold (always raw cosine here) means the same
     * thing whether it's applied by us (as in [findClusters]) or by the index itself (as in
     * [findSimilarWithScores]). Inverse of [toRawCosine].
     */
    private fun toEngineScore(rawCosineThreshold: Double): Double = (1.0 + rawCosineThreshold) / 2.0

    /**
     * DELETE_ORPHAN (not DELETE_ALL) so shared `:Source` nodes survive unless this was their last
     * reference.
     *
     * The last provenance path still going through the object view. It handles parallel revisions:
     * deleting a proposition that cites one source at two revisions takes both edges and leaves that
     * source standing while anything else cites it. `deleting a proposition takes its parallel
     * revision edges and only its own orphaned source` pins that against a real Neo4j, which is why
     * the raw-Cypher rewrite the write and read paths needed is not needed here.
     */
    @Transactional
    override fun delete(id: String): Boolean =
        graphObjectManager.delete<PropositionWithProvenanceView>(id, CascadeType.DELETE_ORPHAN) > 0

    @Transactional(readOnly = true)
    override fun count(): Int = graphObjectManager.count<PropositionView>().toInt()

    /**
     * Batch `SET` in one round trip instead of the SPI default's per-id find-then-save. Runs in a
     * transaction of its own: callers commonly invoke this from inside a `readOnly = true` query
     * transaction (e.g. Memory's eager load), which cannot itself take a write. On SQLite it joins a
     * caller's transaction instead: that transaction holds the file's write lock, so one of the
     * touch's own could not commit until the caller's ended. SQLite's read-only transactions still
     * take writes. Empty [ids] is a no-op — no need to open a transaction for nothing.
     */
    // SUPPORTS lets SQLite join the caller. Only the separate transaction can be rolled back
    // on the other backends.
    @Transactional(propagation = Propagation.SUPPORTS, readOnly = true, noRollbackFor = [Throwable::class])
    override fun touchAccessed(ids: Collection<String>) {
        if (ids.isEmpty()) return
        val touch = { refreshAccess(ids) }
        if (inGraphWriteTransaction()) {
            touch()
            return
        }

        AccessUpdateAdvice.runTouch(this, touch)
    }

    private object AccessUpdateAdvice : TransactionAspectSupport() {

        /**
         * A direct call uses the caller's transaction, if any. An advised call uses the same manager
         * Spring selected for the method, so it can still write from a read-only caller on Neo4j.
         *
         * @param target the repository receiving the call
         * @param touch updates the access stamps
         */
        fun runTouch(target: DrivinePropositionRepository, touch: () -> Unit) {
            val name = "${target.javaClass.name}.touchAccessed"
            val info = currentTransactionInfo()?.takeIf { it.joinpointIdentification == name }
            val manager = info?.transactionManager
            if (manager == null) {
                touch()
                return
            }
            TransactionTemplate(manager).apply {
                propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
                setName(name)
            }.executeWithoutResult { touch() }
        }
    }

    private fun refreshAccess(ids: Collection<String>, contextId: String? = null) {
        if (ids.isEmpty()) return
        val scope = if (contextId == null) "" else " AND p.contextId = \$contextId"
        val params = buildMap {
            put("ids", ids.distinct())
            put("now", Instant.now())
            if (contextId != null) put("contextId", contextId)
        }
        persistenceManager.execute(
            cypherQuery(
                "MATCH (p:Proposition) WHERE p.id IN \$ids$scope SET p.lastAccessed = \$now, ${Stamps.setClause("p")}"
            ).bind(params),
        )
    }

    /**
     * Filtered count pushed into the DB: same `where` block as [query], counted server-side instead
     * of materialising and sizing the rows. Non-default decay can't push onto the materialised
     * `effectiveConfidence` column, so that case falls back to counting [query]'s live-decay result.
     *
     * A [PropositionQuery.limit] caps the count, mirroring the SPI default (`query(query).size`) and
     * the in-memory store, which both size a limit-truncated result — a server-side `count()` would
     * otherwise count every match and ignore the cap.
     */
    @Transactional(readOnly = true)
    override fun count(query: PropositionQuery): Int {
        if (needsLiveDecay(query)) return query(query).size
        val counted = graphObjectManager.count<PropositionView> {
            where { applyFilters(query, includeEffectiveConfidence = true) }
        }.toInt()
        return query.limit?.let { minOf(it, counted) } ?: counted
    }

    /**
     * Case-insensitive keyword-overlap probe pushed into the DB. The typed DSL has no
     * case-insensitive `CONTAINS` and no list-comprehension, and there's no full-text index (see
     * [luceneSyntaxNotes]), so this drops to hand-written Cypher: `size([t IN $tokens WHERE
     * toLower(p.text) CONTAINS t]) > 0`, ordered by that overlap then effective confidence. Only the
     * structured filters this statement understands are handled; a [base] carrying anything else
     * (entity, level, temporal, non-default decay, …) falls back to the portable default, which still
     * pushes [base]'s filters through [query].
     */
    @Transactional(readOnly = true)
    override fun keywordOverlap(base: PropositionQuery, tokens: List<String>, limit: Int): List<Proposition> = readSnapshot.read {
        if (tokens.isEmpty() || limit <= 0) return@read emptyList()
        if (!keywordPushable(base)) return@read super.keywordOverlap(base, tokens, limit)

        val lowered = tokens.map { it.lowercase() }.distinct()
        val conds = listOfNotNull(
            base.contextId?.let { "p.contextId = \$contextId" },
            base.statuses?.takeIf { it.isNotEmpty() }?.let { "p.status IN \$statuses" },
            base.minEffectiveConfidence?.let { "p.effectiveConfidence >= \$minEc" },
            base.minImportance?.let { "p.importance >= \$minImp" }
        )
        val params = buildMap {
            put("tokens", lowered)
            put("limit", limit)
            base.contextId?.let { put("contextId", it.value) }
            base.statuses?.takeIf { it.isNotEmpty() }?.let { statuses ->
                put("statuses", statuses.map { it.name })
            }
            base.minEffectiveConfidence?.let { put("minEc", it) }
            base.minImportance?.let { put("minImp", it) }
        }
        val whereHead = if (conds.isEmpty()) "" else "WHERE " + conds.joinToString(" AND ")

        // A single-column RETURN yields the raw column values (here proposition ids), not row maps.
        @Suppress("UNCHECKED_CAST")
        val ids = persistenceManager.query(
            cypherQuery(
                """
                MATCH (p:Proposition)
                $whereHead
                WITH p, size([t IN ${'$'}tokens WHERE toLower(p.text) CONTAINS t]) AS overlap
                WHERE overlap > 0
                RETURN p.id AS id
                ORDER BY overlap DESC, coalesce(p.effectiveConfidence, -1.0) DESC
                LIMIT ${'$'}limit
                """.trimIndent()
            ).bind(params)
        ) as List<String>

        val byId = hydrate(ids)
        ids.mapNotNull { byId[it] }
    }

    /**
     * True when [keywordOverlap]'s hand-written Cypher covers every filter [base] carries. It handles
     * contextId, statuses, minEffectiveConfidence, and minImportance; anything else routes to the
     * portable default so the result stays correct (just less optimal).
     */
    private fun keywordPushable(base: PropositionQuery): Boolean =
        base.entityId == null && base.anyEntityIds == null && base.allEntityIds == null &&
            base.minLevel == null && base.maxLevel == null &&
            base.createdAfter == null && base.createdBefore == null &&
            base.revisedAfter == null && base.revisedBefore == null &&
            base.accessedAfter == null && base.accessedBefore == null &&
            base.minReinforceCount == null && base.minTrustScore == null && base.pinned == null &&
            base.minConfidence == null && base.belowEffectiveConfidence == null &&
            base.metadataEquals.isNullOrEmpty() &&
            base.effectiveConfidenceAsOf == null && base.decayK == DEFAULT_DECAY_K

    /**
     * Re-embed every proposition by writing a fresh vector onto each node. Lighter than the
     * interface default (which re-saves the whole view): it SETs only `embedding`, leaving mentions
     * and other properties untouched.
     *
     * IT RECONCILES ITS OWN INDEX. A same-shape re-embed needs no DDL, and used to be the only
     * case this handled — the index was left to the host, which had to know that only one order
     * works. A change of embedding model makes the stored vectors disagree with the index whether
     * the new model is wider or narrower, so the shape is checked here and the index remade around
     * the rewrite when it has moved.
     *
     * ONE BAD PROPOSITION DOES NOT SINK THE RUN. Each proposition is embedded on its own, and the
     * vectors are written in batches of [REEMBED_WRITE_BATCH], each batch committed atomically by
     * Drivine's own transaction. A proposition whose embed fails keeps its node; if its old vector
     * no longer matches the index width it is cleared, so the index never describes a vector of
     * the wrong shape and the proposition is simply absent from vector search until retried. When
     * anything failed, [PropositionReembedIncompleteException] is thrown AFTER the index is back,
     * naming the failed ids. Re-running this is the retry: every write is an idempotent SET.
     *
     * NOT `@Transactional`, and that is the point of this method's shape.
     *
     * Neo4j will not take schema work and data work in one transaction. Doing the index DDL inside
     * the transactional rewrite deadlocked: the DDL runs on its own session and waits on the
     * schema locks the open data transaction holds, while that transaction waits to commit. The
     * request never returned, and the graph was left with the index dropped and the vectors not
     * yet rewritten — observed on a live appliance, a transaction Running for ten minutes with no
     * current query.
     *
     * So the DDL sits on either side of the writes rather than inside a transaction with them.
     * Between the drop and the remake there is a window in which proposition search finds nothing;
     * that is inherent to changing the shape of an index and is why the caller is told the index
     * was recreated. The remake happens whether the rewrite succeeded or threw.
     *
     * NOT_SUPPORTED, not a bare absence of the annotation: this CLASS carries `@Transactional`, so
     * saying nothing here still runs the whole method in a transaction and reproduces the deadlock.
     * It also suspends a transaction a CALLER already opened, which is the same hazard arriving
     * from outside — [save] overrides the class default for its own reasons and is the precedent.
     *
     * @throws PropositionReembedIncompleteException when some propositions could not be embedded;
     * all others were written and the index is restored
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    override fun reembedAll(): PropositionReembedReport {
        logger.info("reembedAll start: model={} dim={}", embeddingService.name, embeddingService.dimensions)
        val spec = vectorIndexSpec(embeddingService.dimensions)
        /*
         * `IndexManager.ensure` is deliberately non-destructive: against an index of a different
         * shape it reports Drift and changes nothing. That makes it the question "does the stored
         * index still describe what this model produces?" as well as the means of creating one —
         * and the answer is the same whether the model got WIDER or NARROWER, since a shape either
         * matches or it does not.
         *
         * Drop before re-embedding rather than recreate after, the order DrivineStore already uses
         * for chunks and entities: an index left standing through the run spends it describing a
         * shape none of the rewritten vectors have.
         */
        val shapeChanged = persistenceManager.indexes.ensure(spec) is EnsureResult.Drift
        if (shapeChanged) {
            logger.info("Embedding shape changed; dropping {} and remaking it after the re-embed", spec.effectiveName)
            persistenceManager.indexes.drop(spec)
        }
        val outcome = try {
            rewriteEveryEmbedding()
        } catch (e: Throwable) {
            // Throwable, not Exception: whatever escapes, the index is remade before it does.
            if (shapeChanged) remakeIndexAfterFailure(spec, e)
            throw e
        }
        if (shapeChanged) persistenceManager.indexes.ensure(spec)
        val report = PropositionReembedReport(propositions = outcome.rewritten, indexRecreated = shapeChanged)
        if (outcome.failures.isNotEmpty() || outcome.notAttempted.isNotEmpty()) {
            // The exception names every failed proposition and carries the causes; logging them here too
            // would report the same failure twice.
            throw PropositionReembedIncompleteException.of(report, outcome.failures, outcome.notAttempted)
        }
        logger.info(
            "reembedAll done: propositions={} model={} indexRecreated={}",
            outcome.rewritten, embeddingService.name, shapeChanged,
        )
        return report
    }

    /**
     * The index must come back even when the rewrite threw. A failure to remake it is attached to
     * the original failure rather than replacing it, and logged, since the caller then has an
     * index to fix as well as a rewrite to retry.
     */
    private fun remakeIndexAfterFailure(spec: VectorIndexSpec, failure: Throwable) {
        try {
            persistenceManager.indexes.ensure(spec)
        } catch (e: Exception) {
            // No stack trace: it travels with the rethrown failure as a suppressed exception.
            logger.error(
                "reembedAll failed AND could not remake {}; vector search is down until it is: {}",
                spec.effectiveName,
                e.message,
            )
            failure.addSuppressed(e)
        }
    }

    /** What [rewriteEveryEmbedding] managed: vectors written, and the propositions it could not embed. */
    private data class RewriteOutcome(
        val rewritten: Int,
        val failures: Map<String, Throwable>,
        val notAttempted: List<String>,
    )

    /** First id the last [reembedAll] skipped. The next call starts there. Not kept across a restart. */
    private var reembedResumeFromId: String? = null

    /**
     * Recompute and write every proposition's vector, isolating each embed so one failure costs
     * only its own proposition.
     *
     * Deliberately not `@Transactional`. It used to carry the annotation, but it is only ever
     * called from [reembedAll] on `this`, and a self-invocation never passes through Spring's proxy
     * — so the annotation did nothing, whatever the visibility. That was the right outcome by
     * accident: a single transaction around every write is what this method must NOT have now,
     * since it would discard every successful vector on the first failed write and hold the
     * transaction open across thousands of remote embedding calls. Instead each batch goes through
     * [PersistenceManager.executeBatch], which with no ambient transaction commits the batch
     * atomically on its own.
     *
     * A WRITE failure (the database, not the embedder) still propagates; batches already committed
     * stay committed, and a rerun rewrites them harmlessly.
     */
    private fun rewriteEveryEmbedding(): RewriteOutcome {
        val views = graphObjectManager.loadAll<PropositionView> {
            where { proposition.contextId.isNotNull() } // skip malformed/foreign :Proposition nodes (see findAll)
        }.filter { it.proposition.text.isNotBlank() }.startingAt(reembedResumeFromId) { it.proposition.id }
        val dimensions = embeddingService.dimensions
        // Once the service has failed too many times in a row, most of the rest are not attempted: each
        // would wait out its own timeout, and vector search is down until the index is back. A skipped
        // proposition has its stale vector cleared, and gets it back if a later pass embeds it.
        val breaker = ConsecutiveFailureBreaker()
        val failures = linkedMapOf<String, Throwable>()
        val batchResults = breaker.attemptEach(
            views,
            chunkSize = REEMBED_WRITE_BATCH,
            onChunk = { batch ->
                persistenceManager.executeBatch(
                    batch.map { (view, result) -> rewriteOf(view.proposition.id, result, dimensions) },
                )
                batch.forEach { (view, result) -> result?.exceptionOrNull()?.let { failures[view.proposition.id] = it } }
            },
        ) { view -> embeddingService.embed(view.proposition.text) }
            .map { (view, result) -> view.proposition.id to result }
        val notAttempted = batchResults.filter { (_, result) -> result == null }.map { (id, _) -> id }
        notAttempted.firstOrNull()?.let { reembedResumeFromId = it }
        if (notAttempted.isNotEmpty()) {
            logger.warn(
                "reembedAll: skipped embedding {} proposition(s) after {} consecutive failures",
                notAttempted.size,
                breaker.maxConsecutiveFailures,
            )
        }
        return RewriteOutcome(
            rewritten = views.size - failures.size - notAttempted.size,
            failures = failures,
            notAttempted = notAttempted,
        )
    }

    /**
     * The write for one proposition: its new vector, or, if it failed or was not attempted, removing
     * a vector whose width no longer matches the model.
     */
    private fun rewriteOf(id: String, result: Result<FloatArray>?, dimensions: Int): QuerySpecification<*> {
        val vector = result?.getOrNull()
        if (vector != null) {
            return cypherQuery("MATCH (p:Proposition {id: \$id}) SET p.embedding = \$embedding, ${Stamps.setClause("p")}")
                .bind(mapOf("id" to id, "embedding" to vector.toList()))
        }
        result?.exceptionOrNull()?.let {
            logger.warn("reembedAll: could not embed proposition {}; it keeps no vector of the wrong width: {}", id, it.message)
        }
        return cypherQuery(CLEAR_MISMATCHED_EMBEDDING)
            .bind(mapOf("id" to id, "dimensions" to dimensions))
    }

    /** First id the last [embedMissing] did not attempt. The next call starts there. Not kept across a restart. */
    @Volatile
    private var embedMissingResumeFromId: String? = null

    /**
     * Embeds the propositions stored with no `embedding`, and only those, writing each vector in
     * batches of [REEMBED_WRITE_BATCH] as [reembedAll] does. See [PropositionRepository.embedMissing].
     *
     * Each vector is written only while the node still has no `embedding` and holds the text that
     * was embedded, so a proposition saved again meanwhile keeps what that save wrote. Blank text
     * has nothing to embed and is not waiting. No index DDL: the vectors are the model's current
     * width, which the index already describes.
     *
     * NOT_SUPPORTED for the reason [reembedAll] gives: no transaction is held open across the calls
     * to the embedding service, and each batch commits on its own.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    override fun embedMissing(): PropositionReembedReport {
        val waiting = waitingForEmbedding().startingAt(embedMissingResumeFromId) { it.id }
        val failures = linkedMapOf<String, Throwable>()
        val results = ConsecutiveFailureBreaker().attemptEach(
            waiting,
            chunkSize = REEMBED_WRITE_BATCH,
            onChunk = { batch ->
                val writes = batch.mapNotNull { (proposition, result) ->
                    result?.exceptionOrNull()?.let { failures[proposition.id] = it }
                    result?.getOrNull()?.let { vector ->
                        cypherQuery(SET_MISSING_EMBEDDING).bind(
                            mapOf("id" to proposition.id, "text" to proposition.text, "embedding" to vector.toList()),
                        )
                    }
                }
                if (writes.isNotEmpty()) persistenceManager.executeBatch(writes)
            },
        ) { proposition -> embeddingService.embed(proposition.text) }
        val notAttempted = results.filter { (_, result) -> result == null }.map { (proposition, _) -> proposition.id }
        notAttempted.firstOrNull()?.let { embedMissingResumeFromId = it }
        val report = PropositionReembedReport(
            propositions = waiting.size - failures.size - notAttempted.size,
            indexRecreated = false,
        )
        if (failures.isNotEmpty() || notAttempted.isNotEmpty()) {
            throw PropositionReembedIncompleteException.of(report, failures, notAttempted)
        }
        if (report.propositions > 0) {
            logger.info("embedMissing done: propositions={} model={}", report.propositions, embeddingService.name)
        }
        return report
    }

    /** The id and text of each proposition with no `embedding` and text to embed. */
    private fun waitingForEmbedding(): List<WaitingProposition> {
        @Suppress("UNCHECKED_CAST")
        val rows = persistenceManager.query(cypherQuery(WAITING_FOR_EMBEDDING)) as List<Map<String, Any?>>
        return rows.mapNotNull { row ->
            val id = row["id"] as? String ?: return@mapNotNull null
            val text = row["text"] as? String ?: return@mapNotNull null
            WaitingProposition(id, text).takeIf { text.isNotBlank() }
        }
    }

    /** A proposition [embedMissing] embeds, as it was read: the vector is written only if the text is the same. */
    private data class WaitingProposition(val id: String, val text: String)

    /**
     * The same items, starting at [id] and wrapping around, so [reembedAll] and [embedMissing] each
     * start where their last run stopped. An unknown or leading [id] leaves the list as it is.
     */
    private fun <T> List<T>.startingAt(id: String?, idOf: (T) -> String): List<T> {
        val index = if (id == null) -1 else indexOfFirst { idOf(it) == id }
        return if (index <= 0) this else drop(index) + take(index)
    }

    @Transactional
    override fun clearAll(): Int = clearMatching(contextId = null, contextIdPrefix = null)

    @Transactional
    override fun clearByContext(contextId: String): Int = clearMatching(contextId = contextId, contextIdPrefix = null)

    @Transactional
    override fun clearByContextPrefix(contextIdPrefix: String): Int =
        clearMatching(contextId = null, contextIdPrefix = contextIdPrefix)

    /**
     * Cascade-aware bulk clear via [CLEAR_PROPOSITIONS] (`queries/clear_propositions.cypher`): deletes the
     * matched propositions and their `:Mention` nodes, then prunes any `:Source` left with no remaining
     * `DERIVED_FROM` edge — a plain `DETACH DELETE p` would orphan both. Both filters are optional (null
     * skips that predicate; both null clears everything); returns the number of propositions deleted.
     */
    private fun clearMatching(contextId: String?, contextIdPrefix: String?): Int {
        val deleted = persistenceManager.getOne(
            QuerySpecification.withStatement(CLEAR_PROPOSITIONS)
                .bind(mapOf("contextId" to contextId, "contextIdPrefix" to contextIdPrefix))
                .transform(Long::class.java)
        ).toInt()
        logger.info("Cleared {} propositions (contextId={}, prefix={})", deleted, contextId, contextIdPrefix)
        return deleted
    }

    // ========================================================================
    // GraphQueryCapable — entity-axis graph queries pushed down to Cypher
    // ========================================================================

    /**
     * This backend confines every entity-axis walk to a supplied context in its own Cypher (a
     * `p.contextId = $ctx` predicate on each hop), so the portable facade routes context-scoped
     * queries straight down here instead of falling back to the proposition-edge path.
     */
    override val honorsContextFilter: Boolean get() = true

    @Transactional(readOnly = true)
    override fun neighborhood(entityId: String, depth: Int): GraphNeighborhood =
        neighborhood(entityId, depth, null as ContextId?)

    /**
     * Native entity neighbourhood: [GraphProjectionCypher.neighborhood] walks the entity projection
     * in Neo4j and hands back each reachable entity, its shortest hop distance, and the proposition
     * ids on a shortest final hop into it. We only hydrate those `via` propositions (via the lean
     * view) — the traversal itself never leaves the database. A non-null [contextId] confines the
     * walk to that context (every hop's proposition must match); null is unscoped. Called directly
     * (bypassing the facade's own ceiling), this bounds the walk at [GraphProjectionCypher.MAX_DEPTH].
     */
    @Transactional(readOnly = true)
    override fun neighborhood(entityId: String, depth: Int, contextId: ContextId?): GraphNeighborhood =
        neighborhoodNative(entityId, depth, contextId, GraphProjectionCypher.MAX_DEPTH)

    /**
     * Same walk as above, but bounded by the caller's own [maxDepth] ceiling instead of the store's
     * hard cap — this is the overload [com.embabel.dice.query.graph.GraphQuery] actually calls, so a
     * facade configured with a smaller (or larger) ceiling than [GraphProjectionCypher.MAX_DEPTH] gets
     * a walk that honors it, clamped at that hard cap.
     */
    @Transactional(readOnly = true)
    override fun neighborhood(entityId: String, depth: Int, contextId: ContextId?, maxDepth: Int): GraphNeighborhood =
        neighborhoodNative(entityId, depth, contextId, clampToNativeCeiling(maxDepth))

    private fun neighborhoodNative(entityId: String, depth: Int, contextId: ContextId?, ceiling: Int): GraphNeighborhood = readSnapshot.read {
        val bound = depth.coerceIn(1, ceiling)
        val params = mutableMapOf<String, Any>("origin" to entityId)
        contextId?.let { params["ctx"] = it.value }
        @Suppress("UNCHECKED_CAST")
        val rows = persistenceManager.query(
            cypherQuery(GraphProjectionCypher.neighborhood(bound, contextId))
                .bind(params) as QuerySpecification<Any>,
        ).filterIsInstance<Map<*, *>>()

        val byId = hydrate(rows.flatMap { it["viaIds"].asStringList() })
        val neighbours = rows.map { row ->
            RelatedEntity(
                entityId = row["entityId"] as String,
                via = row["viaIds"].asStringList().distinct().mapNotNull { byId[it] },
                distance = (row["distance"] as Number).toInt(),
            )
        }
        GraphNeighborhood(entityId = entityId, neighbours = neighbours)
    }

    @Transactional(readOnly = true)
    override fun pathBetween(entityIdA: String, entityIdB: String): List<GraphPath> =
        pathBetween(entityIdA, entityIdB, null as ContextId?)

    /**
     * Native shortest path: [GraphProjectionCypher.pathBetween] returns the shortest entity sequence
     * (up to [GraphProjectionCypher.MAX_DEPTH] hops) and the connecting proposition ids; empty when
     * the two entities are unreachable. Same-entity is the trivial one-node path, as in the portable
     * facade. A non-null [contextId] confines every hop to that context; null is unscoped. Called
     * directly (bypassing the facade's own ceiling), this bounds the walk at
     * [GraphProjectionCypher.MAX_DEPTH].
     */
    @Transactional(readOnly = true)
    override fun pathBetween(entityIdA: String, entityIdB: String, contextId: ContextId?): List<GraphPath> =
        pathBetweenNative(entityIdA, entityIdB, contextId, GraphProjectionCypher.MAX_DEPTH)

    /**
     * Same walk as above, but bounded by the caller's own [maxDepth] ceiling instead of the store's
     * hard cap — this is the overload [com.embabel.dice.query.graph.GraphQuery] actually calls, so a
     * facade configured with a smaller (or larger) ceiling than [GraphProjectionCypher.MAX_DEPTH] gets
     * a walk that honors it, clamped at that hard cap.
     */
    @Transactional(readOnly = true)
    override fun pathBetween(entityIdA: String, entityIdB: String, contextId: ContextId?, maxDepth: Int): List<GraphPath> =
        pathBetweenNative(entityIdA, entityIdB, contextId, clampToNativeCeiling(maxDepth))

    private fun pathBetweenNative(entityIdA: String, entityIdB: String, contextId: ContextId?, ceiling: Int): List<GraphPath> = readSnapshot.read {
        if (entityIdA == entityIdB) return@read listOf(GraphPath(entityIds = listOf(entityIdA), edges = emptyList()))
        val params = mutableMapOf<String, Any>("a" to entityIdA, "b" to entityIdB)
        contextId?.let { params["ctx"] = it.value }
        @Suppress("UNCHECKED_CAST")
        val row = persistenceManager.query(
            cypherQuery(GraphProjectionCypher.pathBetween(ceiling, contextId))
                .bind(params) as QuerySpecification<Any>,
        ).filterIsInstance<Map<*, *>>().firstOrNull() ?: return@read emptyList()

        val edgeIds = row["edgeIds"].asStringList()
        val byId = hydrate(edgeIds)
        listOf(
            GraphPath(
                entityIds = row["entityIds"].asStringList(),
                edges = edgeIds.mapNotNull { byId[it] },
            ),
        )
    }

    /**
     * Clamp a caller-supplied depth ceiling to this store's hard cap, warning when the caller asked
     * for more than the walk can give. A silent truncation here is exactly the bug this clamp exists
     * to avoid, so it logs instead of quietly dropping hops.
     */
    private fun clampToNativeCeiling(requestedMaxDepth: Int): Int {
        if (requestedMaxDepth > GraphProjectionCypher.MAX_DEPTH) {
            logger.warn(
                "Requested maxDepth {} exceeds native graph query ceiling {}; clamping to the ceiling",
                requestedMaxDepth,
                GraphProjectionCypher.MAX_DEPTH,
            )
        }
        return GraphProjectionCypher.clampDepth(requestedMaxDepth)
    }

    @Transactional(readOnly = true)
    override fun whyExplain(propositionId: String): PropositionLineage? =
        whyExplain(propositionId, null)

    /**
     * Native lineage: read the proposition's own durable fields (provenance, grounding, reinforcement,
     * status, temporal) and resolve its abstraction sources via [findSources]. A non-null [contextId]
     * treats a proposition in another context as absent (null), matching the portable facade's scoped
     * lineage. Null when no such proposition exists.
     */
    @Transactional(readOnly = true)
    override fun whyExplain(propositionId: String, contextId: ContextId?): PropositionLineage? = readSnapshot.read {
        val prop = findById(propositionId) ?: return@read null
        if (contextId != null && prop.contextId != contextId) return@read null
        PropositionLineage(
            proposition = prop,
            provenanceEntries = prop.provenanceEntries,
            groundingChunkIds = prop.grounding,
            sources = findSources(prop),
            reinforceCount = prop.reinforceCount,
            status = prop.status,
            temporal = prop.temporal,
        )
    }

    private fun readPropositions(spec: GraphQuerySpec<PropositionViewQueryDsl>.() -> Unit): List<Proposition> =
        readSnapshot.read {
            persistenceManager.readPropositions(graphObjectManager.loadAll<PropositionView>(spec))
        }

    private fun readScoredPropositions(load: () -> List<Scored<PropositionView>>): List<SimilarityResult<Proposition>> =
        readSnapshot.read {
            val hits = load()
            persistenceManager.readPropositions(hits.map { it.value }).zip(hits) { proposition, hit ->
                SimilarityResult(match = proposition, score = toRawCosine(hit.score))
            }
        }

    /** Load the given proposition ids through the lean view, mapped and keyed by id. */
    private fun hydrate(ids: List<String>): Map<String, Proposition> {
        val distinct = ids.distinct()
        if (distinct.isEmpty()) return emptyMap()
        return readPropositions { where { proposition.id inList distinct } }.associateBy { it.id }
    }

    @Suppress("UNCHECKED_CAST")
    private fun Any?.asStringList(): List<String> = (this as? List<String>) ?: emptyList()

    companion object {
        /**
         * How a proposition save treats `HAS_MENTION`: the view's list is the whole list, and a
         * `:Mention` the save drops is deleted once nothing else points at it.
         */
        internal val REPLACE_MENTIONS: RelationshipWrite =
            Replace(PropositionView::mentions, removedTargets = RemovedTargets.DELETE_UNREFERENCED)

        /** How many times a checked save is made before a stale node is reported to the caller. */
        private const val STALE_SAVE_ATTEMPTS = 3

        /** Stripe count for save-time dedup locks. */
        private const val DEDUP_STRIPES = 64

        /**
         * Propositions embedded and written per committed batch in [reembedAll]: bounds both the
         * transaction and the vectors held in memory at once.
         */
        private const val REEMBED_WRITE_BATCH = 500

        /**
         * Removes a vector whose width no longer matches the model, for a proposition that could
         * not be re-embedded. A vector of the right width is left alone.
         */
        private val CLEAR_MISMATCHED_EMBEDDING =
            """
            MATCH (p:Proposition {id: ${'$'}id})
            WHERE p.embedding IS NOT NULL AND size(p.embedding) <> ${'$'}dimensions
            REMOVE p.embedding
            SET ${Stamps.setClause("p")}
            """.trimIndent()

        /**
         * The propositions [embedMissing] embeds. `contextId` skips malformed or foreign
         * `:Proposition` nodes, as [findAll] does.
         */
        private val WAITING_FOR_EMBEDDING =
            """
            MATCH (p:Proposition)
            WHERE p.embedding IS NULL AND p.contextId IS NOT NULL AND p.text IS NOT NULL
            RETURN {id: p.id, text: p.text} AS row
            """.trimIndent()

        /** Writes a vector [embedMissing] computed, unless the node got one or changed text meanwhile. */
        private val SET_MISSING_EMBEDDING =
            """
            MATCH (p:Proposition {id: ${'$'}id})
            WHERE p.embedding IS NULL AND p.text = ${'$'}text
            SET p.embedding = ${'$'}embedding, ${Stamps.setClause("p")}
            """.trimIndent()

        /**
         * What every minted evidence key starts with. A ref lacking it is a locator key from before
         * revisions existed. Locator keys are kind-prefixed (`uri:`, `file:`, `content:`,
         * `connector:`), so the two forms cannot be confused.
         */
        private const val EVIDENCE_KEY_PREFIX = "dice-provenance:"

        /**
         * The node label and embedding property the proposition vector index covers. These mirror
         * the `@VectorIndex` annotation on `PropositionNode.embedding`, which `loadNearest` reads but
         * can't be configured — so they're the canonical identity every other path derives from.
         */
        const val VECTOR_INDEX_LABEL = "Proposition"
        const val VECTOR_INDEX_PROPERTY = "embedding"

        /**
         * The one vector-index name every search path must agree on. Drivine derives it as
         * `{label}_{property}_vector` from the annotation, and `findClusters` and the schema (DDL)
         * are wired to this same value, so all three (`loadNearest`, `findClusters`, schema) hit the
         * same index.
         */
        const val VECTOR_INDEX = VECTOR_INDEX_LABEL + "_" + VECTOR_INDEX_PROPERTY + "_vector"

        /**
         * The proposition vector index, at a given embedding width.
         *
         * Here rather than in the autoconfiguration because it is built entirely from the three
         * constants above, which this class already owns as the canonical identity — and because
         * [reembedAll] needs it at runtime, where a bean method is out of reach. The
         * autoconfiguration's schema catalog reads it from here, so the startup DDL and the
         * re-embed cannot describe different indexes.
         */
        fun vectorIndexSpec(dimensions: Int): VectorIndexSpec = VectorIndexSpec(
            label = VECTOR_INDEX_LABEL,
            property = VECTOR_INDEX_PROPERTY,
            dimensions = dimensions,
            similarity = SimilarityFunction.COSINE,
            name = VECTOR_INDEX,
        )

        /** Mirrors the [PropositionQuery.decayK] default; the materialised column is computed at this k. */
        private const val DEFAULT_DECAY_K = Proposition.DEFAULT_DECAY_K

        /**
         * Cascade-aware bulk-clear Cypher, externalised to `queries/clear_propositions.cypher` so it runs
         * standalone for bench-testing. Loaded once via Drivine's [QueryLoader] (which doesn't cache).
         */
        private val CLEAR_PROPOSITIONS: CypherStatement = CypherStatement(QueryLoader.loadQuery("clear_propositions"))
    }
}
