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
import com.embabel.dice.incremental.BookmarkKey
import com.embabel.dice.storage.DiceStoreLayout
import com.embabel.dice.storage.DrivineChunkHistoryStore
import com.embabel.dice.storage.DrivinePropositionRepository
import com.embabel.dice.storage.TestApplication
import com.embabel.dice.storage.cypherQuery
import com.embabel.dice.store.ContextReadScope
import com.embabel.dice.store.ReadBudget
import com.embabel.dice.store.ReadKeywordQuery
import com.embabel.dice.store.ReadOrder
import com.embabel.dice.store.ScopedReadSpec
import com.zaxxer.hikari.HikariDataSource
import org.drivine.connection.JdbcConnectionProvider
import org.drivine.manager.PersistenceManager
import org.drivine.migration.Declaration
import org.drivine.migration.Kind
import org.drivine.migration.MigrationReport
import org.drivine.migration.StoreLayoutMigration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.sql.DriverManager
import java.time.Instant

/**
 * A DICE SQLite database written with Drivine 0.6.2 (store layout 1) must be migrated before
 * 0.10.0 will open it. This test migrates the checked-in fixture, starts the store against it,
 * and checks scoped creation order, the latest chunk bookmark, and application metadata types.
 */
@SpringBootTest(classes = [TestApplication::class])
class SqliteLayout1MigrationIntegrationTest {

    @Autowired
    private lateinit var repository: DrivinePropositionRepository

    @Autowired
    private lateinit var chunkHistoryStore: DrivineChunkHistoryStore

    @Autowired
    private lateinit var persistenceManager: PersistenceManager

    @Test
    fun `after migration startup scoped order and the latest bookmark still work`() {
        val scope = ScopedReadSpec.of(ContextReadScope.ofValues("team"))
        val reads = repository.scopedReads()
        val ordered = reads.matchKeywords(
            scope,
            ReadKeywordQuery.forTokens("alpha").withOrder(ReadOrder.CREATED_DESC),
            ReadBudget.ofRows(3),
        )
        assertEquals(listOf("newest", "middle", "older"), ordered.map { it.id })

        val bookmark = chunkHistoryStore.getLastBookmark(BookmarkKey(ContextId("team"), "fixture-source"))
        assertEquals(40, bookmark?.endIndex)
    }

    @Test
    fun `a declared legacy timestamp and an identical literal stay distinct after a proposition edit`() {
        fun assertMetadataPredicates() {
            assertEquals(listOf(METADATA_PROPOSITION_ID), matchesMetadata("observedAt", legacyTimestamp))
            assertEquals(emptyList<String>(), matchesMetadata("observedAt", legacyTimestamp.toString()))
            assertEquals(listOf(METADATA_PROPOSITION_ID), matchesMetadata("literal", legacyTimestamp.toString()))
            assertEquals(emptyList<String>(), matchesMetadata("literal", legacyTimestamp))
        }

        assertMetadataPredicates()
        val loaded = requireNotNull(repository.findById(METADATA_PROPOSITION_ID))
        repository.save(loaded.withPinned(true))
        assertMetadataPredicates()
    }

    private fun matchesMetadata(key: String, value: Any): List<String> = persistenceManager.query(
        cypherQuery("MATCH (p:Proposition) WHERE p.`metadata.$key` = \$value RETURN p.id AS id")
            .bind(mapOf("value" to value))
            .transform(String::class.java),
    )

    companion object {
        private const val METADATA_PROPOSITION_ID = "other-ctx"
        private val legacyTimestamp = Instant.parse("2026-01-02T00:00:00.123456001Z")
        private val migratedDb = Files.createTempFile("dice-layout1-migrated-", ".db").also { Files.delete(it) }

        init {
            val fixture = requireNotNull(
                SqliteLayout1MigrationIntegrationTest::class.java.getResourceAsStream(
                    "/sqlite/layout1-from-0.6.2.db",
                ),
            ) { "missing test resource /sqlite/layout1-from-0.6.2.db" }
            fixture.use { Files.copy(it, migratedDb, StandardCopyOption.REPLACE_EXISTING) }

            // Layout 1 stored both property kinds as JSON strings.
            DriverManager.getConnection("jdbc:sqlite:$migratedDb").use { connection ->
                connection.prepareStatement(
                    """
                    UPDATE drivine_node
                    SET props = json_set(props, '$."metadata.observedAt"', ?, '$."metadata.literal"', ?)
                    WHERE json_extract(props, '$.id') = ?
                    """.trimIndent(),
                ).use { statement ->
                    statement.setString(1, legacyTimestamp.toString())
                    statement.setString(2, legacyTimestamp.toString())
                    statement.setString(3, METADATA_PROPOSITION_ID)
                    check(statement.executeUpdate() == 1) { "missing fixture proposition $METADATA_PROPOSITION_ID" }
                }
            }

            val provider = JdbcConnectionProvider.sqlite("neo", migratedDb.toString())
            try {
                val migration = StoreLayoutMigration(provider)
                val declarations = DiceStoreLayout.declarations() +
                    Declaration("Proposition", "metadata.observedAt", Kind.DATE_TIME)
                val report = migration.migrate(declarations)
                check(report.status == MigrationReport.Status.MIGRATED) {
                    "layout-1 migration failed: ${report.status} ${report.message}"
                }
                val rerun = migration.migrate(declarations)
                check(rerun.status == MigrationReport.Status.CURRENT) {
                    "layout-1 migration rerun failed: ${rerun.status} ${rerun.message}"
                }
            } finally {
                (provider.nativeDriver as? HikariDataSource)?.close()
            }
        }

        @JvmStatic
        @DynamicPropertySource
        fun sqliteProperties(registry: DynamicPropertyRegistry) {
            registry.add("database.datasources.neo.type") { "SQLITE" }
            registry.add("database.datasources.neo.database-name") { migratedDb.toString() }
            registry.add("database.datasources.neo.host") { "" }
            registry.add("database.datasources.neo.port") { "0" }
        }
    }
}
