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
import org.drivine.manager.PersistenceManager
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.time.Instant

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
