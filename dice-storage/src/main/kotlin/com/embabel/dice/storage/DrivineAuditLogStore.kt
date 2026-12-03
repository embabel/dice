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

import com.embabel.dice.audit.AbstractAuditLog
import com.embabel.dice.audit.AuditActorRef
import com.embabel.dice.audit.AuditAttribution
import com.embabel.dice.audit.AuditCoverageException
import com.embabel.dice.audit.AuditEntry
import com.embabel.dice.audit.AuditKind
import com.embabel.dice.audit.AuditRecord
import com.embabel.dice.audit.AuditTransactionParticipation
import com.embabel.dice.audit.AuditedProposition
import com.embabel.dice.proposition.Proposition
import com.fasterxml.jackson.annotation.JsonAutoDetect
import org.drivine.connection.DatabaseType
import org.drivine.manager.DelegatingPersistenceManager
import org.drivine.manager.PersistenceManager
import org.jetbrains.annotations.ApiStatus
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.core.json.JsonWriteFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.MapperFeature
import tools.jackson.databind.cfg.DateTimeFeature
import tools.jackson.databind.cfg.EnumFeature
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinFeature
import tools.jackson.module.kotlin.KotlinModule
import tools.jackson.module.kotlin.readValue
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.function.Supplier

/**
 * Durable audit for a Drivine proposition repository. Register [AuditLogSchema.forRegistration]
 * for storage ownership and publish a Drivine catalog using [diceStorageCatalog]. Target the
 * catalog at the repository's datasource and share its transaction manager. Pass the direct
 * [org.drivine.manager.PersistenceManagerFactory] manager for that datasource so audit can
 * mark its native transaction for rollback.
 *
 * Every mutation locks the context header before reading it. Sequence assignment, baseline
 * installation, and erasure then share that transaction with the proposition write. SQLite
 * requires IMMEDIATE transactions. Drivine's default SQLite datasource configures this mode.
 * Replay takes the same fence on an existing header to keep the baseline and records consistent
 * with concurrent erasure.
 */
@ApiStatus.Experimental
class DrivineAuditLogStore @JvmOverloads constructor(
    persistenceManager: PersistenceManager,
    transactionManager: PlatformTransactionManager,
    private val clock: Clock = Clock.systemUTC(),
) : AbstractAuditLog() {

    private val persistenceManager = requireNotNull(persistenceManager as? DelegatingPersistenceManager) {
        "Durable audit requires the direct Drivine PersistenceManagerFactory manager"
    }

    override val transactionParticipation = AuditTransactionParticipation.JOINS_HOST_TRANSACTION
    private val progressionTime = Any()
    private val transactions = TransactionTemplate(transactionManager)
    private val independentWrites = TransactionTemplate(transactionManager).apply {
        propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW
    }
    private val sqliteReadOnlyAccess = TransactionTemplate(transactionManager).apply { isReadOnly = true }

    internal fun uses(manager: PersistenceManager, transactionManager: PlatformTransactionManager?): Boolean =
        persistenceManager === manager && transactions.transactionManager === transactionManager

    internal fun now(): Instant = clock.instant()

    internal fun <T> duringWorldProgression(contextId: String, action: () -> T): T = locked(contextId) { state ->
        // A transaction-time read must see both sides of the handoff at the same instant.
        TransactionSynchronizationManager.bindResource(progressionTime, recordedAt(state))
        try {
            action()
        } finally {
            TransactionSynchronizationManager.unbindResource(progressionTime)
        }
    }

    override fun initializeBaseline(contextId: String, cutover: Instant, completeSnapshot: Collection<Proposition>) {
        val claims = baselineOf(contextId, completeSnapshot)
        require(cutover <= clock.instant()) { "Audit cutover cannot be in the future" }
        locked(contextId) { state ->
            check(state.cutover == null || (state.invalid && cutover > state.cutover)) {
                "A valid audit baseline cannot be replaced"
            }
            check(state.lastRecordedAt == null || cutover >= state.lastRecordedAt) {
                "Audit cutover cannot precede existing records"
            }
            update(
                """
                MATCH (c:$CONTEXT {contextId: ${'$'}contextId})
                SET c.cutover = ${'$'}cutover, c.baseline = ${'$'}baseline, c.baselineSize = ${'$'}size,
                    c.baselineSequence = ${'$'}sequence, c.invalid = false
                """.trimIndent(),
                bindings(contextId) + mapOf(
                    "cutover" to cutover.toString(),
                    "baseline" to auditPayloadMapper.writeValueAsString(claims),
                    "size" to claims.size,
                    "sequence" to state.sequence,
                ),
            )
        }
    }

    override fun append(contextId: String, entry: AuditEntry): AuditRecord {
        requireAppend(contextId, entry)
        return locked(contextId) { state -> appendLocked(contextId, state, entry) }
    }

    override fun appendAfterCommit(contextId: String, entry: AuditEntry): AuditRecord =
        transaction(independentWrites) { append(contextId, entry) }

    override fun eraseContext(contextId: String, actor: AuditActorRef?): AuditRecord = locked(contextId) { state ->
        if (state.cutover == null && state.sequence > 0 && state.lastErasure == state.sequence) {
            return@locked records(contextId, state.sequence - 1, 1).single().also {
                check(it.kind == AuditKind.ERASURE)
            }
        }
        val entry = AuditEntry(
            AuditKind.ERASURE,
            attribution = AuditAttribution(actor),
            erasedRecordCount = state.sequence - state.lastErasure,
            erasedBaselineCount = state.baselineSize,
        )
        val parameters = bindings(contextId)
        update("MATCH (n:$RECORD {contextId: ${'$'}contextId}) DELETE n", parameters)
        val tombstone = appendLocked(contextId, state, entry)
        update(
            """
            MATCH (c:$CONTEXT {contextId: ${'$'}contextId})
            SET c.cutover = null, c.baseline = null, c.baselineSize = 0, c.baselineSequence = 0,
                c.invalid = false, c.lastErasure = ${'$'}sequence
            """.trimIndent(),
            parameters + ("sequence" to tombstone.sequence),
        )
        tombstone
    }

    override fun <T> duringWrite(contextId: String, action: Supplier<T>): T =
        locked(contextId) { action.get() }

    override fun duringAccessTouch(contextId: String, action: Runnable) {
        val boundary = when {
            !TransactionSynchronizationManager.isCurrentTransactionReadOnly() -> transactions
            // SQLite's first statement takes the file's writer lock even in a read-only Spring
            // transaction. The same connection can refresh access metadata and hold the audit fence.
            persistenceManager.type == DatabaseType.SQLITE -> sqliteReadOnlyAccess
            else -> independentWrites
        }
        locked(contextId, boundary) { action.run() }
    }

    override fun <T> duringPropositionCreations(
        contextId: String,
        propositionIds: Collection<String>,
        action: Supplier<T>,
    ): T = locked(contextId) {
        // Persist only fixed numeric stripes. Lock ordering is independent of the save order
        // and applies across contexts, so colliding IDs cannot deadlock a single-context batch.
        val stripes = propositionIds.map { Math.floorMod(it.hashCode(), IDENTITY_STRIPES) }.distinct().sorted()
        for (stripe in stripes) {
            update(
                """
                MERGE (f:${AuditLogSchema.IDENTITY_FENCE} {stripe: ${'$'}stripe})
                SET f.lockToken = ${'$'}token
                """.trimIndent(),
                mapOf("stripe" to stripe, "token" to UUID.randomUUID().toString()),
            )
        }
        action.get()
    }

    override fun invalidateCoverage(contextId: String) {
        locked(contextId) {
            update("MATCH (c:$CONTEXT {contextId: ${'$'}contextId}) SET c.invalid = true", bindings(contextId))
        }
    }

    override fun history(contextId: String, propositionId: String): List<AuditRecord> {
        requireContext(contextId)
        require(propositionId.isNotBlank())
        return readRecords(
            """
            MATCH (n:$RECORD {contextId: ${'$'}contextId, propositionId: ${'$'}proposition})
            $RECORD_PROJECTION
            ORDER BY n.sequence
            """.trimIndent(),
            bindings(contextId) + ("proposition" to propositionId),
            contextId,
        )
    }

    override fun query(contextId: String, afterSequence: Long, limit: Int): List<AuditRecord> {
        requirePage(contextId, afterSequence, limit)
        return records(contextId, afterSequence, limit)
    }

    override fun timeline(contextId: String): AuditTimeline = transaction {
        val state = lock(contextId, create = false, includeBaseline = true)
        if (state == null || state.cutover == null) {
            return@transaction AuditTimeline(null, null, clock.instant(), 0, 0, emptyList(), emptyList())
        }
        val baseline: List<AuditedProposition> = decode(requireNotNull(state.baseline))
        if (baseline.size.toLong() != state.baselineSize) throw AuditCoverageException()
        AuditTimeline(
            state.cutover, state.cutover.takeIf { state.invalid }, recordedAt(state),
            state.baselineSequence, state.sequence, baseline, records(contextId, state.baselineSequence, null),
        )
    }

    private fun appendLocked(contextId: String, state: ContextState, entry: AuditEntry): AuditRecord {
        val sequence = Math.addExact(state.sequence, 1)
        val time = recordedAt(state)
        val params = bindings(contextId) + mapOf(
            "sequence" to sequence, "recordedAt" to time.toString(),
            "propositionId" to entry.propositionId, "payload" to auditPayloadMapper.writeValueAsString(entry),
        )
        update(
            """
            MATCH (c:$CONTEXT {contextId: ${'$'}contextId})
            SET c.sequence = ${'$'}sequence, c.lastRecordedAt = ${'$'}recordedAt
            CREATE (n:$RECORD {
                contextId: ${'$'}contextId, sequence: ${'$'}sequence, recordedAt: ${'$'}recordedAt, payload: ${'$'}payload
            })
            SET n.propositionId = ${'$'}propositionId
            """.trimIndent(),
            params,
        )
        return AuditRecord(contextId, sequence, time, entry)
    }

    private fun recordedAt(state: ContextState): Instant =
        maxOf(
            TransactionSynchronizationManager.getResource(progressionTime) as? Instant ?: clock.instant(),
            state.cutover ?: Instant.MIN,
            state.lastRecordedAt ?: Instant.MIN,
        )

    private fun records(contextId: String, after: Long, limit: Int?): List<AuditRecord> {
        val query = """
            MATCH (n:$RECORD {contextId: ${'$'}contextId})
            WHERE n.sequence > ${'$'}after
            $RECORD_PROJECTION
            ORDER BY n.sequence
        """.trimIndent()
        val params = bindings(contextId) + ("after" to after)
        return if (limit == null) readRecords(query, params, contextId)
        else readRecords("$query LIMIT ${'$'}limit", params + ("limit" to limit), contextId)
    }

    private fun readRecords(query: String, params: Map<String, Any?>, contextId: String): List<AuditRecord> =
        rows(query, params).map { row ->
            val storedContext = row["contextId"] as String
            if (storedContext != contextId) throw AuditCoverageException()
            AuditRecord(
                storedContext, row.long("sequence"), Instant.parse(row["recordedAt"] as String),
                decode(row["payload"] as String),
            ).also { record ->
                if (record.propositionId != row["propositionId"] ||
                    (record.before != null && record.before?.contextId != contextId) ||
                    (record.after != null && record.after?.contextId != contextId)
                ) throw AuditCoverageException()
            }
        }

    private fun <T> locked(
        contextId: String,
        boundary: TransactionTemplate = transactions,
        action: (ContextState) -> T,
    ): T {
        requireContext(contextId)
        return transaction(boundary) { action(checkNotNull(lock(contextId, create = true))) }
    }

    private fun lock(contextId: String, create: Boolean, includeBaseline: Boolean = false): ContextState? {
        val pattern = "(c:$CONTEXT {contextId: ${'$'}contextId})"
        val match = if (create) {
            "MERGE $pattern ON CREATE SET c.sequence = 0, c.baselineSequence = 0, c.baselineSize = 0, c.lastErasure = 0"
        } else "MATCH $pattern"
        // Only replay needs the snapshot payload. Read it under the same context fence.
        val baselineProjection = if (includeBaseline) ", baseline: c.baseline" else ""
        return rows(
            """
            $match
            SET c.lockToken = ${'$'}lockToken
            RETURN {sequence: c.sequence, cutover: c.cutover, baselineSize: c.baselineSize,
                baselineSequence: c.baselineSequence, lastErasure: c.lastErasure, invalid: c.invalid,
                lastRecordedAt: c.lastRecordedAt$baselineProjection}
            """.trimIndent(),
            bindings(contextId) + ("lockToken" to UUID.randomUUID().toString()),
        ).singleOrNull()?.let { row ->
            ContextState(
                row.long("sequence"), row.instant("cutover"), row["baseline"] as String?,
                row.long("baselineSize"), row.long("baselineSequence"), row.long("lastErasure"),
                row["invalid"] == true || (row["invalid"] as? Number)?.toInt() == 1,
                row.instant("lastRecordedAt"),
            )
        }
    }

    private fun <T> transaction(template: TransactionTemplate = transactions, action: () -> T): T {
        // Entering a Spring template can install synchronization on a native Drivine transaction.
        val synchronizedCaller = TransactionSynchronizationManager.isActualTransactionActive() &&
            TransactionSynchronizationManager.isSynchronizationActive()
        return checkNotNull(template.execute { status ->
            val joined = !status.isNewTransaction
            check(!joined || synchronizedCaller) {
                "Joining an audit write requires a synchronized Spring-managed transaction"
            }
            try {
                TransactionResult(action())
            } catch (failure: Throwable) {
                if (joined) rejectCommit()
                throw failure
            }
        }).value
    }

    private fun rejectCommit() {
        // A native Drivine owner can outlive a participating Spring template's synchronization.
        // Record the rollback on the transaction itself, which honors rollbackOnCompletion.
        persistenceManager.contextHolder.currentTransaction?.rollbackOnCompletion = true
        // Surface a commit failure to Spring callers that catch the original exception.
        TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
            override fun beforeCommit(readOnly: Boolean) {
                throw IllegalStateException("A joined DICE audit operation failed")
            }
        })
    }

    private fun update(query: String, params: Map<String, Any?>) =
        persistenceManager.execute(cypherQuery(query).bind(params))

    private fun rows(query: String, params: Map<String, Any?>): List<Map<*, *>> =
        persistenceManager.query(cypherQuery(query).bind(params)).map { it as Map<*, *> }

    private fun bindings(contextId: String) = mapOf("contextId" to contextId)

    private fun Map<*, *>.long(field: String): Long = (get(field) as Number).toLong()

    private fun Map<*, *>.instant(field: String): Instant? = (get(field) as String?)?.let(Instant::parse)

    private class TransactionResult<T>(val value: T)

    private data class ContextState(
        val sequence: Long,
        val cutover: Instant?,
        val baseline: String?,
        val baselineSize: Long,
        val baselineSequence: Long,
        val lastErasure: Long,
        val invalid: Boolean,
        val lastRecordedAt: Instant?,
    )

    private companion object {
        private const val CONTEXT = AuditLogSchema.CONTEXT
        private const val RECORD = AuditLogSchema.RECORD
        private const val IDENTITY_STRIPES = 256

        private const val RECORD_PROJECTION =
            "RETURN {contextId: n.contextId, sequence: n.sequence, recordedAt: n.recordedAt, " +
                "propositionId: n.propositionId, payload: n.payload}"

        inline fun <reified T> decode(payload: String): T =
            try { auditPayloadMapper.readValue<T>(payload) } catch (_: Exception) { throw AuditCoverageException() }
    }
}

/** Reads and writes audit baselines and entries, keeping the payload format already stored in the graph. */
internal val auditPayloadMapper: JsonMapper = JsonMapper.builder()
    .addModule(KotlinModule.Builder().disable(KotlinFeature.StrictNullChecks).build())
    .enable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS)
    .enable(DateTimeFeature.WRITE_DURATIONS_AS_TIMESTAMPS)
    // Integer timestamps are epoch milliseconds, as Jackson 2 wrote them with nanoseconds off. Decimals are seconds.
    .disable(DateTimeFeature.READ_DATE_TIMESTAMPS_AS_NANOSECONDS)
    .disable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
    .disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
    .disable(JsonWriteFeature.COMBINE_UNICODE_SURROGATES_IN_UTF8)
    .disable(EnumFeature.WRITE_ENUMS_USING_TO_STRING)
    .disable(EnumFeature.READ_ENUMS_USING_TO_STRING)
    .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
    .changeDefaultVisibility { it.withGetterVisibility(JsonAutoDetect.Visibility.NONE)
        .withIsGetterVisibility(JsonAutoDetect.Visibility.NONE)
        .withFieldVisibility(JsonAutoDetect.Visibility.ANY) }
    .build()
