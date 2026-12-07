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
package com.embabel.dice.storage.sqlite

import com.embabel.agent.core.ContextId
import com.embabel.dice.proposition.EntityMention
import com.embabel.dice.proposition.MentionRole
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.storage.DrivinePropositionRepository
import com.embabel.dice.storage.GraphDecayManager
import com.embabel.dice.storage.TestApplication
import com.embabel.dice.storage.cypherQuery
import com.embabel.dice.store.ContextReadScope
import com.embabel.dice.store.ReadBudget
import com.embabel.dice.store.ReadCriteria
import com.embabel.dice.store.ReadQuery
import com.embabel.dice.store.ScopedReadSpec
import org.drivine.manager.StatelessGraphObjectManager
import org.drivine.manager.PersistenceManager
import org.drivine.query.QuerySpecification
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.Mockito.mock
import org.springframework.aop.framework.ProxyFactory
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource
import org.springframework.transaction.interceptor.TransactionInterceptor
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Value
import org.springframework.transaction.PlatformTransactionManager
import org.sqlite.SQLiteErrorCode
import org.sqlite.SQLiteException
import java.sql.DriverManager
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.OffsetTime
import java.time.Period
import java.time.ZonedDateTime

/**
 * On Drivine before 0.10.0 a SQLite proposition whose timestamp ended in `.123456001Z` aborted
 * the decay sweep across every context. 0.10.0 keeps that nanosecond on save and reload, and the
 * sweep finishes for both contexts.
 */
@SpringBootTest(classes = [TestApplication::class])
class SqliteNanosecondTimestampIntegrationTest {

    @Autowired
    private lateinit var repository: DrivinePropositionRepository

    @Autowired
    private lateinit var persistenceManager: PersistenceManager

    @AfterEach
    fun cleanUp() {
        repository.clearAll()
    }

    @Test
    fun `a nanosecond timestamp survives save and reload and the sweep finishes in both contexts`() {
        val nano = Instant.parse("2026-01-02T00:00:00.123456001Z")
        val nanoContext = ContextId("nano-ctx")
        val otherContext = ContextId("other-ctx")
        val withNanos = repository.save(
            ghost("The clock ticks past the microsecond", nanoContext)
                .copy(created = nano, contentRevised = nano, metadataRevised = nano, lastAccessed = nano),
        )
        val other = repository.save(ghost("A fact in another context", otherContext))

        assertEquals(nano, repository.findById(withNanos.id)!!.created)
        assertEquals(nano, repository.findById(withNanos.id)!!.contentRevised)

        GraphDecayManager(repository, persistenceManager).materializeAll()

        assertNotNull(decayUpdatedAt(withNanos.id), "the nanosecond proposition was swept")
        assertNotNull(decayUpdatedAt(other.id), "the other context was swept too")
    }

    @Test
    fun `editing a loaded proposition preserves the stored type of temporal and text metadata`() {
        val timestamp = Instant.parse("2026-01-02T00:00:00.123456001Z")
        val typed = repository.save(ghost("Timestamp", ContextId("typed")).copy(metadata = mapOf("test" to timestamp)))
        val text = repository.save(ghost("Text", ContextId("typed")).copy(metadata = mapOf("test" to timestamp.toString())))

        fun matches(value: Any) = persistenceManager.query(
            cypherQuery("MATCH (p:Proposition) WHERE p.`metadata.test` = \$value RETURN p.id AS id")
                .bind(mapOf("value" to value))
                .transform(String::class.java),
        ).toSet()

        assertEquals(setOf(typed.id), matches(timestamp))
        assertEquals(setOf(text.id), matches(timestamp.toString()))
        repository.save(repository.findById(typed.id)!!.withPinned(true))
        repository.save(repository.findById(text.id)!!.withPinned(true))
        assertEquals(setOf(typed.id), matches(timestamp))
        assertEquals(setOf(text.id), matches(timestamp.toString()))

        repository.save(repository.findById(typed.id)!!.copy(metadata = mapOf("test" to timestamp.toString())))
        assertEquals(emptySet<String>(), matches(timestamp))
        assertEquals(setOf(typed.id, text.id), matches(timestamp.toString()))
        repository.save(repository.findById(typed.id)!!.copy(metadata = emptyMap()))
        assertEquals(setOf(text.id), matches(timestamp.toString()))
    }

    @Test
    fun `batch reads preserve native temporal kinds including temporal lists`() {
        val timestamp = Instant.parse("2026-01-02T00:00:00.123456001Z")
        val values: Map<String, Any> = mapOf(
            "instant" to timestamp,
            "offset" to OffsetDateTime.parse("2026-01-02T03:15:07.123456001+02:00"),
            "zone" to ZonedDateTime.parse("2026-01-02T03:15:07.123456001+01:00[Europe/Paris]"),
            "date" to LocalDate.parse("2026-01-02"),
            "localDateTime" to LocalDateTime.parse("2026-01-02T03:15:07"),
            "localTime" to LocalTime.parse("03:15:07"),
            "offsetTime" to OffsetTime.parse("03:15:07-05:00"),
            "duration" to Duration.ofNanos(-123456001),
            "period" to Period.of(1, 2, 3),
            "times" to listOf(timestamp, timestamp.plusNanos(1)),
            "labels" to listOf(timestamp.toString(), timestamp.plusNanos(1).toString()),
            "mixed" to listOf(timestamp, timestamp.toString(), 9L),
            "tooManyWeeks" to "P2147483647W",
            "oddOffset" to "00:00:01+01:02:03",
            "oddTimestamp" to "2026-01-02T03:15:07+01:02:03",
            "largestPeriod" to Period.of(Int.MAX_VALUE, Int.MAX_VALUE, 1),
            "smallestPeriod" to Period.of(Int.MIN_VALUE, Int.MIN_VALUE, -1),
        )
        val context = ContextId("temporal-metadata")
        val saved = repository.save(ghost("Temporal values", context).copy(metadata = values))
        repository.save(repository.findByContextId(context).single().withPinned(true))

        for ((key, value) in values) {
            val matched = persistenceManager.query(
                cypherQuery("MATCH (p:Proposition {id: \$id}) WHERE p[\$key] = \$value RETURN p.id AS id")
                    .bind(mapOf("id" to saved.id, "key" to "metadata.$key", "value" to value))
                    .transform(String::class.java),
            )
            assertEquals(listOf(saved.id), matched, key)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["scoped", "direct-id", "direct-context", "proxied-id"])
    fun `metadata hydration sees the same edit as row selection`(
        route: String,
        @Autowired graph: StatelessGraphObjectManager,
        @Autowired transactions: PlatformTransactionManager,
        @Value("\${database.datasources.neo.database-name}") file: String,
    ) {
        val date = LocalDate.parse("2026-01-02")
        val original = repository.save(ghost("Versioned metadata", ContextId("snapshot")).copy(
            pinned = true, metadata = mapOf("test" to date.toString(), "nativeDate" to date),
        ))

        DriverManager.getConnection("jdbc:sqlite:$file").use { writer ->
            writer.createStatement().use { it.execute("PRAGMA busy_timeout=0") }
            fun edit() = writer.prepareStatement(
                """
                UPDATE drivine_node SET props = json_set(props, '$.pinned', json('false'),
                    '$."metadata.test"', json_extract(props, '$."metadata.nativeDate"'))
                WHERE json_extract(props, '$.id') = ?
                """.trimIndent(),
            ).use { it.setString(1, original.id); it.executeUpdate() }

            var attempted = false
            var committed = false
            // The view has been loaded. Attempt the write at the start of the type lookup.
            val intercepted = object : PersistenceManager by persistenceManager {
                override fun <T : Any> query(spec: QuerySpecification<T>): List<T> {
                    if ("candidates" in spec.parameters && !attempted) {
                        attempted = true
                        try {
                            committed = edit() == 1
                        } catch (busy: SQLiteException) {
                            if (busy.resultCode != SQLiteErrorCode.SQLITE_BUSY) throw busy
                        }
                    }
                    return persistenceManager.query(spec)
                }
            }
            val manual = DrivinePropositionRepository(graph, intercepted, mock(), transactions)
            val row = when (route) {
                "direct-id" -> manual.findById(original.id)!!
                "direct-context" -> manual.findByContextId(original.contextId).single()
                "proxied-id" -> {
                    val proxied = ProxyFactory(manual).apply {
                        isProxyTargetClass = true
                        addAdvice(TransactionInterceptor(transactions, AnnotationTransactionAttributeSource()))
                    }.proxy as DrivinePropositionRepository
                    proxied.findById(original.id)!!
                }
                else -> {
                    val scope = ScopedReadSpec.of(ContextReadScope.ofValues("snapshot"))
                    val query = ReadQuery.of(ReadCriteria.empty().withPinned(true))
                    manual.scopedReads().query(scope, query, ReadBudget.ofRows(1)).single()
                }
            }
            assertEquals(true, attempted)
            assertEquals(true, row.pinned)
            assertEquals(date.toString(), row.metadata["test"])

            if (!committed) assertEquals(1, edit())
            val updated = repository.findById(original.id)!!
            assertEquals(false, updated.pinned)
            assertEquals(date, updated.metadata["test"])
        }
    }

    private fun decayUpdatedAt(id: String): Instant? = persistenceManager.maybeGetOne(
        cypherQuery("MATCH (p:Proposition {id: \$id}) RETURN p.decayUpdatedAt AS at")
            .bind(mapOf("id" to id))
            .transform(Instant::class.java),
    )

    private fun ghost(text: String, context: ContextId) = Proposition(
        contextId = context,
        text = text,
        mentions = listOf(EntityMention(span = "the ghost", type = "Ghost", role = MentionRole.SUBJECT)),
        confidence = 0.9,
    )

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun sqliteProperties(registry: DynamicPropertyRegistry) = SqliteTestStore.registerProperties(registry)
    }
}
