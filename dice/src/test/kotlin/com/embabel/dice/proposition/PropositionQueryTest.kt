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
import com.embabel.dice.common.DiceMetadataKeys
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

class PropositionQueryTest {

    private val testContextId = ContextId("test-context")

    @Nested
    inner class MultiEntityFieldDefaults {

        @Test
        fun `anyEntityIds is null by default`() {
            val query = PropositionQuery()
            assertNull(query.anyEntityIds)
        }

        @Test
        fun `allEntityIds is null by default`() {
            val query = PropositionQuery()
            assertNull(query.allEntityIds)
        }
    }

    @Nested
    inner class WitherMethods {

        @Test
        fun `withAnyEntity sets anyEntityIds`() {
            val query = PropositionQuery().withAnyEntity("alice", "bob")
            assertEquals(listOf("alice", "bob"), query.anyEntityIds)
        }

        @Test
        fun `withAnyEntityIds sets anyEntityIds from list`() {
            val query = PropositionQuery().withAnyEntityIds(listOf("alice", "bob"))
            assertEquals(listOf("alice", "bob"), query.anyEntityIds)
        }

        @Test
        fun `withAllEntities sets allEntityIds`() {
            val query = PropositionQuery().withAllEntities("alice", "bob")
            assertEquals(listOf("alice", "bob"), query.allEntityIds)
        }

        @Test
        fun `withAllEntityIds sets allEntityIds from list`() {
            val query = PropositionQuery().withAllEntityIds(listOf("alice", "bob"))
            assertEquals(listOf("alice", "bob"), query.allEntityIds)
        }

        @Test
        fun `withers preserve existing fields`() {
            val query = PropositionQuery(contextId = testContextId, entityId = "carol")
                .withAnyEntity("alice", "bob")
                .withAllEntities("dave")

            assertEquals(testContextId, query.contextId)
            assertEquals("carol", query.entityId)
            assertEquals(listOf("alice", "bob"), query.anyEntityIds)
            assertEquals(listOf("dave"), query.allEntityIds)
        }
    }

    @Nested
    inner class CompanionFactories {

        @Test
        fun `mentioningAllEntities creates query with allEntityIds`() {
            val query = PropositionQuery.mentioningAllEntities("alice", "bob")
            assertEquals(listOf("alice", "bob"), query.allEntityIds)
            assertNull(query.anyEntityIds)
            assertNull(query.entityId)
        }

        @Test
        fun `mentioningAnyEntity creates query with anyEntityIds`() {
            val query = PropositionQuery.mentioningAnyEntity("alice", "bob")
            assertEquals(listOf("alice", "bob"), query.anyEntityIds)
            assertNull(query.allEntityIds)
            assertNull(query.entityId)
        }
    }

    @Nested
    inner class ImportanceSupport {

        @Test
        fun `minImportance is null by default`() {
            val query = PropositionQuery()
            assertNull(query.minImportance)
        }

        @Test
        fun `withMinImportance sets threshold`() {
            val query = PropositionQuery().withMinImportance(0.8)
            assertEquals(0.8, query.minImportance)
        }

        @Test
        fun `orderedByImportance sets IMPORTANCE_DESC`() {
            val query = PropositionQuery().orderedByImportance()
            assertEquals(PropositionQuery.OrderBy.IMPORTANCE_DESC, query.orderBy)
        }
    }

    @Nested
    inner class TrustScoreSupport {

        @Test
        fun `minTrustScore is null by default`() {
            val query = PropositionQuery()
            assertNull(query.minTrustScore)
        }

        @Test
        fun `withMinTrustScore sets threshold`() {
            val query = PropositionQuery.forContextId(testContextId).withMinTrustScore(0.5)
            assertEquals(0.5, query.minTrustScore)
        }

        @Test
        fun `withMinTrustScore preserves existing fields`() {
            val query = PropositionQuery(contextId = testContextId, entityId = "carol")
                .withMinTrustScore(0.7)
            assertEquals(testContextId, query.contextId)
            assertEquals("carol", query.entityId)
            assertEquals(0.7, query.minTrustScore)
        }
    }

    @Nested
    inner class TrustScoreFiltering {

        private fun proposition(
            text: String,
            trustValue: Any? = null,
        ): Proposition {
            val base = Proposition(
                contextId = testContextId,
                text = text,
                mentions = emptyList(),
                confidence = 0.9,
            )
            return if (trustValue == null) base
            else base.withMetadataValue(DiceMetadataKeys.TRUST_SCORE, trustValue)
        }

        private fun queryFilter(
            propositions: List<Proposition>,
            query: PropositionQuery,
        ): List<Proposition> {
            val repo = object : PropositionRepository {
                override fun save(proposition: Proposition) = proposition
                override fun findById(id: String) = propositions.find { it.id == id }
                override fun findByEntity(entityIdentifier: com.embabel.agent.rag.service.RetrievableIdentifier) = emptyList<Proposition>()
                override fun findSimilarWithScores(textSimilaritySearchRequest: com.embabel.common.core.types.TextSimilaritySearchRequest) = emptyList<com.embabel.common.core.types.SimilarityResult<Proposition>>()
                override fun findByStatus(status: PropositionStatus) = emptyList<Proposition>()
                override fun findByGrounding(chunkId: String) = emptyList<Proposition>()
                override fun findByMinLevel(minLevel: Int) = emptyList<Proposition>()
                override fun findAll() = propositions
                override fun delete(id: String) = false
                override fun count() = propositions.size
                override val luceneSyntaxNotes = ""
            }
            return repo.query(query)
        }

        @Test
        fun `minTrustScore keeps high-trust drops low-trust and keeps unscored`() {
            val props = listOf(
                proposition("high trust", trustValue = 0.8),
                proposition("low trust", trustValue = 0.2),
                proposition("unscored fact"),
            )

            val results = queryFilter(
                props,
                PropositionQuery.forContextId(testContextId).withMinTrustScore(0.5),
            )

            val texts = results.map { it.text }.toSet()
            assertEquals(setOf("high trust", "unscored fact"), texts)
        }

        @Test
        fun `minTrustScore coerces a non-Double numeric metadata value`() {
            val props = listOf(
                proposition("int-scored fact", trustValue = 1),
                proposition("low trust", trustValue = 0.2),
            )

            val results = queryFilter(
                props,
                PropositionQuery.forContextId(testContextId).withMinTrustScore(0.5),
            )

            assertEquals(1, results.size)
            assertEquals("int-scored fact", results[0].text)
        }

        @Test
        fun `minTrustScore fails open for a non-finite cached score`() {
            val props = listOf(
                proposition("nan-scored fact", trustValue = Double.NaN),
                proposition("low trust", trustValue = 0.2),
            )

            val results = queryFilter(
                props,
                PropositionQuery.forContextId(testContextId).withMinTrustScore(0.5),
            )

            // NaN has trap-door comparison semantics; treat it as no usable score and
            // let it pass, consistent with the advisory fail-open trust stance.
            assertEquals(setOf("nan-scored fact"), results.map { it.text }.toSet())
        }
    }

    @Nested
    inner class QueryFiltering {

        private fun createProposition(
            text: String,
            entityIds: List<String>,
            importance: Double = 0.5,
        ): Proposition = Proposition(
            contextId = testContextId,
            text = text,
            mentions = entityIds.map { EntityMention(span = it, type = "Person", resolvedId = it) },
            confidence = 0.9,
            importance = importance,
        )

        private fun queryFilter(
            propositions: List<Proposition>,
            query: PropositionQuery,
        ): List<Proposition> {
            // Use the default query() implementation via a trivial repo
            val repo = object : PropositionRepository {
                override fun save(proposition: Proposition) = proposition
                override fun findById(id: String) = propositions.find { it.id == id }
                override fun findByEntity(entityIdentifier: com.embabel.agent.rag.service.RetrievableIdentifier) = emptyList<Proposition>()
                override fun findSimilarWithScores(textSimilaritySearchRequest: com.embabel.common.core.types.TextSimilaritySearchRequest) = emptyList<com.embabel.common.core.types.SimilarityResult<Proposition>>()
                override fun findByStatus(status: PropositionStatus) = emptyList<Proposition>()
                override fun findByGrounding(chunkId: String) = emptyList<Proposition>()
                override fun findByMinLevel(minLevel: Int) = emptyList<Proposition>()
                override fun findAll() = propositions
                override fun delete(id: String) = false
                override fun count() = propositions.size
                override val luceneSyntaxNotes = ""
            }
            return repo.query(query)
        }

        @Test
        fun `anyEntityIds matches propositions mentioning any listed entity`() {
            val props = listOf(
                createProposition("Alice works at Acme", listOf("alice")),
                createProposition("Bob works at Globex", listOf("bob")),
                createProposition("Carol works at Initech", listOf("carol")),
            )

            val results = queryFilter(props, PropositionQuery(anyEntityIds = listOf("alice", "carol")))
            assertEquals(2, results.size)
            assertTrue(results.any { it.text.contains("Alice") })
            assertTrue(results.any { it.text.contains("Carol") })
        }

        @Test
        fun `allEntityIds matches only propositions mentioning all listed entities`() {
            val props = listOf(
                createProposition("Alice and Bob met", listOf("alice", "bob")),
                createProposition("Alice works alone", listOf("alice")),
                createProposition("Bob works alone", listOf("bob")),
            )

            val results = queryFilter(props, PropositionQuery(allEntityIds = listOf("alice", "bob")))
            assertEquals(1, results.size)
            assertTrue(results[0].text.contains("Alice and Bob"))
        }

        @Test
        fun `anyEntityIds with no matches returns empty`() {
            val props = listOf(
                createProposition("Alice works at Acme", listOf("alice")),
            )

            val results = queryFilter(props, PropositionQuery(anyEntityIds = listOf("bob", "carol")))
            assertTrue(results.isEmpty())
        }

        @Test
        fun `allEntityIds with partial matches returns empty`() {
            val props = listOf(
                createProposition("Alice works alone", listOf("alice")),
                createProposition("Bob works alone", listOf("bob")),
            )

            val results = queryFilter(props, PropositionQuery(allEntityIds = listOf("alice", "bob")))
            assertTrue(results.isEmpty())
        }

        @Test
        fun `entityId combined with anyEntityIds applies both constraints`() {
            val props = listOf(
                createProposition("Alice and Bob met", listOf("alice", "bob")),
                createProposition("Alice works alone", listOf("alice")),
                createProposition("Carol and Bob met", listOf("carol", "bob")),
            )

            // entityId = "alice" AND anyEntityIds includes "bob" or "carol"
            val results = queryFilter(
                props,
                PropositionQuery(entityId = "alice", anyEntityIds = listOf("bob", "carol")),
            )
            // Only "Alice and Bob met" matches both: mentions alice (entityId) AND mentions bob (anyEntityIds)
            assertEquals(1, results.size)
            assertTrue(results[0].text.contains("Alice and Bob"))
        }

        @Test
        fun `minImportance filters propositions below threshold`() {
            val props = listOf(
                createProposition("Weather is nice", listOf("alice"), importance = 0.2),
                createProposition("Alice is a senior engineer", listOf("alice"), importance = 0.5),
                createProposition("Mary is about to have surgery", listOf("mary"), importance = 1.0),
            )

            val results = queryFilter(props, PropositionQuery(minImportance = 0.5))
            assertEquals(2, results.size)
            assertTrue(results.none { it.text.contains("Weather") })
        }

        @Test
        fun `IMPORTANCE_DESC orders by importance descending`() {
            val props = listOf(
                createProposition("Low importance", listOf("a"), importance = 0.2),
                createProposition("High importance", listOf("b"), importance = 0.9),
                createProposition("Medium importance", listOf("c"), importance = 0.5),
            )

            val results = queryFilter(props, PropositionQuery(orderBy = PropositionQuery.OrderBy.IMPORTANCE_DESC))
            assertEquals(3, results.size)
            assertEquals("High importance", results[0].text)
            assertEquals("Medium importance", results[1].text)
            assertEquals("Low importance", results[2].text)
        }
    }

    @Nested
    inner class StatusSetFiltering {

        private fun proposition(
            text: String,
            status: PropositionStatus,
        ): Proposition = Proposition(
            contextId = testContextId,
            text = text,
            mentions = emptyList(),
            confidence = 0.9,
        ).withStatus(status)

        private fun queryFilter(
            propositions: List<Proposition>,
            query: PropositionQuery,
        ): List<Proposition> {
            val repo = object : PropositionRepository {
                override fun save(proposition: Proposition) = proposition
                override fun findById(id: String) = propositions.find { it.id == id }
                override fun findByEntity(entityIdentifier: com.embabel.agent.rag.service.RetrievableIdentifier) = emptyList<Proposition>()
                override fun findSimilarWithScores(textSimilaritySearchRequest: com.embabel.common.core.types.TextSimilaritySearchRequest) = emptyList<com.embabel.common.core.types.SimilarityResult<Proposition>>()
                override fun findByStatus(status: PropositionStatus) = emptyList<Proposition>()
                override fun findByGrounding(chunkId: String) = emptyList<Proposition>()
                override fun findByMinLevel(minLevel: Int) = emptyList<Proposition>()
                override fun findAll() = propositions
                override fun delete(id: String) = false
                override fun count() = propositions.size
                override val luceneSyntaxNotes = ""
            }
            return repo.query(query)
        }

        private fun mixedFixture(): List<Proposition> = listOf(
            proposition("active fact", PropositionStatus.ACTIVE),
            proposition("promoted fact", PropositionStatus.PROMOTED),
            proposition("stale fact", PropositionStatus.STALE),
            proposition("superseded fact", PropositionStatus.SUPERSEDED),
        )

        @Test
        fun `withStatus bridges to a singleton statuses set`() {
            val query = PropositionQuery().withStatus(PropositionStatus.ACTIVE)
            assertEquals(setOf(PropositionStatus.ACTIVE), query.statuses)
        }

        @Test
        fun `withStatuses vararg builds the set`() {
            val query = PropositionQuery().withStatuses(PropositionStatus.ACTIVE, PropositionStatus.PROMOTED)
            assertEquals(setOf(PropositionStatus.ACTIVE, PropositionStatus.PROMOTED), query.statuses)
        }

        @Test
        fun `multi-status filter matches any status in the set and excludes others`() {
            val results = queryFilter(
                mixedFixture(),
                PropositionQuery().withStatuses(setOf(PropositionStatus.ACTIVE, PropositionStatus.PROMOTED)),
            )
            assertEquals(2, results.size)
            assertEquals(setOf("active fact", "promoted fact"), results.map { it.text }.toSet())
        }

        @Test
        fun `null statuses applies no status filter`() {
            val results = queryFilter(mixedFixture(), PropositionQuery())
            assertNull(PropositionQuery().statuses)
            assertEquals(4, results.size)
        }

        @Test
        fun `empty statuses applies no status filter`() {
            val results = queryFilter(mixedFixture(), PropositionQuery().withStatuses(emptySet()))
            assertEquals(4, results.size)
        }

        @Test
        fun `STALE-only query returns only stale propositions`() {
            val results = queryFilter(
                mixedFixture(),
                PropositionQuery().withStatuses(setOf(PropositionStatus.STALE)),
            )
            assertEquals(1, results.size)
            assertEquals("stale fact", results[0].text)
        }
    }

    @Nested
    inner class MetadataFilter {

        private fun proposition(text: String, metadata: Map<String, Any> = emptyMap()): Proposition =
            Proposition(
                contextId = testContextId,
                text = text,
                mentions = emptyList(),
                confidence = 0.9,
                metadata = metadata,
            )

        private fun matching(propositions: List<Proposition>, query: PropositionQuery): Set<String> =
            propositions.filter { query.matchesFilters(it) }.map { it.text }.toSet()

        @Test
        fun `R1 a null value or a null key is refused`() {
            val nullValue = java.util.HashMap<String, String?>()
            nullValue["repo"] = null
            @Suppress("UNCHECKED_CAST")
            val nullValueMap = nullValue as Map<String, String>

            val nullKey = java.util.HashMap<String?, String>()
            nullKey[null] = "dice"
            @Suppress("UNCHECKED_CAST")
            val nullKeyMap = nullKey as Map<String, String>

            assertThrows(IllegalArgumentException::class.java) { PropositionQuery(metadataEquals = nullValueMap) }
            assertThrows(IllegalArgumentException::class.java) { PropositionQuery(metadataEquals = nullKeyMap) }
            assertThrows(IllegalArgumentException::class.java) { PropositionQuery().withMetadataEquals(nullValueMap) }
            assertThrows(IllegalArgumentException::class.java) { PropositionQuery().withMetadataEquals(nullKeyMap) }
        }

        @Test
        fun `E1 a proposition passes only when every entry is an equal String`() {
            val props = listOf(
                proposition("dice code", mapOf("repo" to "dice", "station" to "code")),
                proposition("dice plate", mapOf("repo" to "dice", "station" to "plate")),
                proposition("Dice code", mapOf("repo" to "Dice", "station" to "code")),
                proposition("me code", mapOf("repo" to "me", "station" to "code")),
            )

            val query = PropositionQuery.forContextId(testContextId)
                .withMetadata("repo", "dice")
                .withMetadata("station", "code")

            assertEquals(setOf("dice code"), matching(props, query))
        }

        @Test
        fun `E2 a stored value of another type never matches its text`() {
            val props = listOf(
                proposition("int seven", mapOf("rank" to 7)),
                proposition("long seven", mapOf("rank" to 7L)),
                proposition("string seven", mapOf("rank" to "7")),
            )

            assertEquals(setOf("string seven"), matching(props, PropositionQuery().withMetadata("rank", "7")))
        }

        @Test
        fun `E3 a proposition with no value under the key fails`() {
            val props = listOf(
                proposition("scoped", mapOf("repo" to "dice")),
                proposition("other key only", mapOf("station" to "code")),
                proposition("no metadata"),
            )

            assertEquals(setOf("scoped"), matching(props, PropositionQuery().withMetadata("repo", "dice")))
        }

        @Test
        fun `E4 a null or empty filter applies no metadata filter`() {
            val props = listOf(
                proposition("scoped", mapOf("repo" to "dice")),
                proposition("int valued", mapOf("repo" to 7)),
                proposition("no metadata"),
            )
            val all = setOf("scoped", "int valued", "no metadata")

            assertNull(PropositionQuery().metadataEquals)
            assertEquals(all, matching(props, PropositionQuery()))
            assertEquals(all, matching(props, PropositionQuery(metadataEquals = emptyMap())))
        }

        @Test
        fun `E5 withMetadata adds or replaces one entry and withMetadataEquals replaces the filter with a copy`() {
            val added = PropositionQuery.forContextId(testContextId)
                .withMetadata("repo", "dice")
                .withMetadata("station", "code")
                .withMetadata("repo", "me")
            assertEquals(mapOf("repo" to "me", "station" to "code"), added.metadataEquals)
            assertEquals(testContextId, added.contextId)

            val callerMap = mutableMapOf("repo" to "dice")
            val replaced = added.withMetadataEquals(callerMap)
            assertEquals(mapOf("repo" to "dice"), replaced.metadataEquals)

            callerMap["repo"] = "changed"
            callerMap["station"] = "plate"
            assertEquals(mapOf("repo" to "dice"), replaced.metadataEquals)
        }

        @Test
        fun `E6 withMetadataEquals of an empty map leaves the filter null`() {
            val base = PropositionQuery.forContextId(testContextId)

            val cleared = base.withMetadata("repo", "dice").withMetadataEquals(emptyMap())

            assertNull(cleared.metadataEquals)
            assertEquals(base, cleared)
            assertNull(base.withMetadataEquals(emptyMap()).metadataEquals)
            assertEquals(base, base.withMetadataEquals(emptyMap()))
        }

        @Test
        fun `positional construction from before metadataEquals still compiles`() {
            val query = PropositionQuery(
                ContextId("c"),
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                Proposition.DEFAULT_DECAY_K,
                null,
                null,
                null,
                null,
                PropositionQuery.OrderBy.NONE,
                5,
                0.5,
            )

            assertEquals(5, query.limit)
            assertNull(query.metadataEquals)
        }
    }
}
