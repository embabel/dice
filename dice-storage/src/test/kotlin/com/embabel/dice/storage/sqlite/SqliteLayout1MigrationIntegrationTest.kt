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
import com.embabel.dice.store.ContextReadScope
import com.embabel.dice.store.ReadBudget
import com.embabel.dice.store.ReadKeywordQuery
import com.embabel.dice.store.ReadOrder
import com.embabel.dice.store.ScopedReadSpec
import com.zaxxer.hikari.HikariDataSource
import org.drivine.connection.JdbcConnectionProvider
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

/**
 * A DICE SQLite database written with Drivine 0.6.2 (store layout 1) must be migrated before
 * 0.10.0 will open it. This test migrates the checked-in fixture, starts the store against it,
 * and checks scoped creation order and the latest chunk bookmark.
 */
@SpringBootTest(classes = [TestApplication::class])
class SqliteLayout1MigrationIntegrationTest {

    @Autowired
    private lateinit var repository: DrivinePropositionRepository

    @Autowired
    private lateinit var chunkHistoryStore: DrivineChunkHistoryStore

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

    companion object {
        private val migratedDb = Files.createTempFile("dice-layout1-migrated-", ".db").also { Files.delete(it) }

        init {
            val fixture = requireNotNull(
                SqliteLayout1MigrationIntegrationTest::class.java.getResourceAsStream(
                    "/sqlite/layout1-from-0.6.2.db",
                ),
            ) { "missing test resource /sqlite/layout1-from-0.6.2.db" }
            fixture.use { Files.copy(it, migratedDb, StandardCopyOption.REPLACE_EXISTING) }

            val provider = JdbcConnectionProvider.sqlite("neo", migratedDb.toString())
            try {
                val report = StoreLayoutMigration(provider).migrate(DiceStoreLayout.declarations())
                check(
                    report.status == MigrationReport.Status.MIGRATED ||
                        report.status == MigrationReport.Status.CURRENT,
                ) { "layout-1 migration failed: ${report.status} ${report.message}" }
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
