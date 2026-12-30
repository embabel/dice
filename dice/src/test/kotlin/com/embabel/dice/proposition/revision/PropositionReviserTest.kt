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
package com.embabel.dice.proposition.revision

import com.embabel.agent.api.common.Ai
import com.embabel.agent.api.common.PromptRunner
import com.embabel.agent.core.ContextId
import com.embabel.agent.rag.service.RetrievableIdentifier
import com.embabel.common.ai.model.LlmOptions
import com.embabel.dice.common.DiceMetadataKeys
import com.embabel.common.core.types.SimilarityResult
import com.embabel.common.core.types.TextSimilaritySearchRequest
import com.embabel.dice.proposition.EntityMention
import com.embabel.dice.proposition.MentionRole
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.PropositionRepository
import com.embabel.dice.proposition.PropositionStatus
import com.embabel.dice.provenance.ProvenanceEntry
import com.embabel.dice.provenance.UriLocator
import com.embabel.dice.spi.ConflictType
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap

private val testContextId = ContextId("test-context")

class PropositionReviserTest {

    @Nested
    inner class RevisionResultTests {

        @Test
        fun `New result contains the proposition`() {
            val prop = createProposition("Alice is a software engineer")
            val result = RevisionResult.New(prop)

            assertTrue(result is RevisionResult.New)
            assertEquals(prop, (result as RevisionResult.New).proposition)
        }

        @Test
        fun `Merged result contains original and revised`() {
            val original = createProposition("Alice is a software engineer", confidence = 0.7)
            val revised = original.copy(confidence = 0.85)
            val result = RevisionResult.Merged(original, revised)

            assertTrue(result is RevisionResult.Merged)
            assertEquals(original, (result as RevisionResult.Merged).original)
            assertEquals(revised, result.revised)
        }

        @Test
        fun `Reinforced result contains original and revised`() {
            val original = createProposition("Alice likes Kotlin", confidence = 0.6)
            val revised = original.copy(confidence = 0.7)
            val result = RevisionResult.Reinforced(original, revised)

            assertTrue(result is RevisionResult.Reinforced)
            assertEquals(original, (result as RevisionResult.Reinforced).original)
            assertEquals(revised, result.revised)
        }

        @Test
        fun `Contradicted result contains original and new`() {
            val original = createProposition("Alice prefers Java", confidence = 0.8)
            val newProp = createProposition("Alice prefers Kotlin", confidence = 0.9)
            val result = RevisionResult.Contradicted(original, newProp)

            assertTrue(result is RevisionResult.Contradicted)
            assertEquals(original, (result as RevisionResult.Contradicted).original)
            assertEquals(newProp, result.new)
        }
    }

    @Nested
    inner class PropositionRelationTests {

        @Test
        fun `all relation types are available`() {
            val relations = PropositionRelation.entries

            assertEquals(5, relations.size)
            assertTrue(relations.contains(PropositionRelation.IDENTICAL))
            assertTrue(relations.contains(PropositionRelation.SIMILAR))
            assertTrue(relations.contains(PropositionRelation.UNRELATED))
            assertTrue(relations.contains(PropositionRelation.CONTRADICTORY))
            assertTrue(relations.contains(PropositionRelation.GENERALIZES))
        }
    }

    @Nested
    inner class ClassifiedPropositionTests {

        @Test
        fun `classified proposition stores all properties`() {
            val prop = createProposition("Test proposition")
            val classified = ClassifiedProposition(
                proposition = prop,
                relation = PropositionRelation.SIMILAR,
                similarity = 0.75,
                reasoning = "Both discuss the same topic"
            )

            assertEquals(prop, classified.proposition)
            assertEquals(PropositionRelation.SIMILAR, classified.relation)
            assertEquals(0.75, classified.similarity)
            assertEquals("Both discuss the same topic", classified.reasoning)
        }

        @Test
        fun `classified proposition with null reasoning`() {
            val prop = createProposition("Test proposition")
            val classified = ClassifiedProposition(
                proposition = prop,
                relation = PropositionRelation.UNRELATED,
                similarity = 0.1,
                reasoning = null
            )

            assertNull(classified.reasoning)
        }
    }

    @Nested
    inner class SimpleReviserTests {

        private lateinit var repository: TestPropositionRepository

        @BeforeEach
        fun setup() {
            repository = TestPropositionRepository()
        }

        @Test
        fun `a proposition with no similar stored one is new`() {
            val prop = createProposition("Alice is a software engineer")

            val result = realReviser().revise(prop, repository)

            assertTrue(result is RevisionResult.New)
        }

        @Test
        fun `identical proposition is merged`() {
            val existing = createProposition("Alice is a software engineer", confidence = 0.7)
            repository.save(existing)

            val newProp = createProposition("Alice is a software engineer", confidence = 0.8)
            val result = realReviser().classifiedToResult(
                newProp,
                listOf(ClassifiedProposition(existing, PropositionRelation.IDENTICAL, 0.95, "Same meaning")),
                repository,
            )

            assertTrue(result is RevisionResult.Merged)
            val merged = result as RevisionResult.Merged
            assertEquals(existing.id, merged.original.id)
            // Merged confidence should be boosted
            assertTrue(merged.revised.confidence > existing.confidence)
        }

        @Test
        fun `similar proposition is reinforced`() {
            val existing = createProposition("Alice is a developer", confidence = 0.6)
            repository.save(existing)

            val newProp = createProposition("Alice works as a software engineer", confidence = 0.8)
            val result = realReviser().classifiedToResult(
                newProp,
                listOf(ClassifiedProposition(existing, PropositionRelation.SIMILAR, 0.7, "Related topic")),
                repository,
            )

            assertTrue(result is RevisionResult.Reinforced)
            val reinforced = result as RevisionResult.Reinforced
            assertEquals(existing.id, reinforced.original.id)
            assertTrue(reinforced.revised.confidence > existing.confidence)
        }

        @Test
        fun `contradictory proposition reduces original confidence`() {
            val existing = createProposition("Alice prefers Java", confidence = 0.8)
            repository.save(existing)

            val newProp = createProposition("Alice prefers Kotlin over Java", confidence = 0.9)
            val result = realReviser().classifiedToResult(
                newProp,
                listOf(ClassifiedProposition(existing, PropositionRelation.CONTRADICTORY, 0.1, "Opposite preference")),
                repository,
            )

            assertTrue(result is RevisionResult.Contradicted)
            val contradicted = result as RevisionResult.Contradicted
            assertTrue(contradicted.original.confidence < 0.8)
            assertEquals(PropositionStatus.CONTRADICTED, contradicted.original.status)
        }

        @Test
        fun `reviseAll processes multiple propositions`() {
            val props = listOf(
                createProposition("Alice is an engineer"),
                createProposition("Bob is a designer"),
                createProposition("Charlie is a manager")
            )

            val results = realReviser().reviseAll(props, repository)

            assertEquals(3, results.size)
            assertTrue(results.all { it is RevisionResult.New })
        }

        @Test
        fun `classify returns empty list for no candidates`() {
            val newProp = createProposition("Test proposition")
            val classified = realReviser().classify(newProp, emptyList())

            assertTrue(classified.isEmpty())
        }
    }

    @Nested
    inner class AutoMergeTests {

        private lateinit var repository: TestPropositionRepository

        @BeforeEach
        fun setup() {
            repository = TestPropositionRepository(defaultScore = 0.97)
        }

        @Test
        fun `high embedding score triggers auto-merge without classification`() {
            val existing = createProposition("Alice is a software engineer", confidence = 0.7)
            repository.save(existing)

            val newProp = createProposition("Alice works as a software engineer", confidence = 0.8)
            val result = realReviser().revise(newProp, repository)

            assertTrue(result is RevisionResult.Merged, "Expected Merged but got ${result::class.simpleName}")
            val merged = result as RevisionResult.Merged
            assertEquals(existing.id, merged.original.id)
            assertTrue(merged.revised.confidence > existing.confidence)
        }

        @Test
        fun `score below threshold falls through to classification`() {
            repository = TestPropositionRepository(defaultScore = 0.90)

            val existing = createProposition("Alice is a software engineer", confidence = 0.7)
            repository.save(existing)

            val newProp = createProposition("Alice works as a developer", confidence = 0.8)

            assertTrue(realReviser().retrieveAndFastPath(newProp, repository) is PendingClassification)
        }

        @Test
        fun `auto-merge disabled with threshold above 1`() {
            repository = TestPropositionRepository(defaultScore = 0.99)

            val existing = createProposition("Alice is a software engineer", confidence = 0.7)
            repository.save(existing)

            val newProp = createProposition("Alice works as a software engineer", confidence = 0.8)

            assertTrue(
                realReviser().withAutoMergeThreshold(1.1).retrieveAndFastPath(newProp, repository) is PendingClassification
            )
        }

        @Test
        fun `reviseAll auto-merges high-score propositions in batch`() {
            val existing1 = createProposition("Alice is a software engineer", confidence = 0.7)
            val existing2 = createProposition("Bob is a designer", confidence = 0.6)
            repository.save(existing1)
            repository.save(existing2)

            val props = listOf(
                createProposition("Alice works as a software engineer", confidence = 0.8),
                createProposition("Bob works as a designer", confidence = 0.8),
            )

            val results = realReviser().reviseAll(props, repository)

            assertEquals(2, results.size)
            assertTrue(results.all { it is RevisionResult.Merged }, "All should be auto-merged")
        }
    }

    @Nested
    inner class DecayAdjustmentTests {

        private lateinit var repository: TestPropositionRepository

        @BeforeEach
        fun setup() {
            repository = TestPropositionRepository()
        }

        @Test
        fun `contradicted proposition gets accelerated decay`() {
            val existing = createProposition("Alice is 30 years old", confidence = 0.8, decay = 0.1)
            repository.save(existing)

            val newProp = createProposition("Alice is 35 years old", confidence = 0.9)
            val result = realReviser().classifiedToResult(
                newProp,
                listOf(ClassifiedProposition(existing, PropositionRelation.CONTRADICTORY, 0.1, "Different age")),
                repository,
            )

            assertTrue(result is RevisionResult.Contradicted)
            val contradicted = result as RevisionResult.Contradicted
            // Decay should increase by 0.15: 0.1 + 0.15 = 0.25
            assertEquals(0.25, contradicted.original.decay, 0.001)
            assertTrue(contradicted.original.decay > existing.decay)
        }

        @Test
        fun `contradicted proposition with zero decay gets nonzero decay`() {
            val existing = createProposition("Alice has 2 cats", confidence = 0.8, decay = 0.0)
            repository.save(existing)

            val newProp = createProposition("Alice has 3 cats", confidence = 0.9)
            val result = realReviser().classifiedToResult(
                newProp,
                listOf(ClassifiedProposition(existing, PropositionRelation.CONTRADICTORY, 0.1, "Different count")),
                repository,
            )

            assertTrue(result is RevisionResult.Contradicted)
            val contradicted = result as RevisionResult.Contradicted
            assertEquals(0.15, contradicted.original.decay, 0.001)
        }

        @Test
        fun `merged proposition gets slowed decay`() {
            val existing = createProposition("Alice works at Google", confidence = 0.7, decay = 0.2)
            repository.save(existing)

            val newProp = createProposition("Alice is employed at Google", confidence = 0.8)
            val result = realReviser().classifiedToResult(
                newProp,
                listOf(ClassifiedProposition(existing, PropositionRelation.IDENTICAL, 0.95, "Same fact")),
                repository,
            )

            assertTrue(result is RevisionResult.Merged)
            val merged = result as RevisionResult.Merged
            // Decay should slow: 0.2 * 0.7 = 0.14
            assertEquals(0.14, merged.revised.decay, 0.001)
            assertTrue(merged.revised.decay < existing.decay)
        }

        @Test
        fun `reinforced proposition gets slightly slowed decay`() {
            val existing = createProposition("Alice likes Kotlin", confidence = 0.6, decay = 0.2)
            repository.save(existing)

            val newProp = createProposition("Alice enjoys programming in Kotlin", confidence = 0.8)
            val result = realReviser().classifiedToResult(
                newProp,
                listOf(ClassifiedProposition(existing, PropositionRelation.SIMILAR, 0.75, "Related")),
                repository,
            )

            assertTrue(result is RevisionResult.Reinforced)
            val reinforced = result as RevisionResult.Reinforced
            // Decay should slow: 0.2 * 0.85 = 0.17
            assertEquals(0.17, reinforced.revised.decay, 0.001)
            assertTrue(reinforced.revised.decay < existing.decay)
        }
    }

    @Nested
    inner class ReinforceCountTests {

        private lateinit var repository: TestPropositionRepository

        @BeforeEach
        fun setup() {
            repository = TestPropositionRepository()
        }

        @Test
        fun `new proposition has zero reinforceCount`() {
            val prop = createProposition("Alice likes music")
            assertEquals(0, prop.reinforceCount)
        }

        @Test
        fun `merged proposition increments reinforceCount`() {
            val existing = createProposition("Alice works at Google", confidence = 0.7)
            repository.save(existing)

            val newProp = createProposition("Alice is employed at Google", confidence = 0.8)
            val result = realReviser().classifiedToResult(
                newProp,
                listOf(ClassifiedProposition(existing, PropositionRelation.IDENTICAL, 0.95, "Same fact")),
                repository,
            )

            assertTrue(result is RevisionResult.Merged)
            assertEquals(1, (result as RevisionResult.Merged).revised.reinforceCount)
        }

        @Test
        fun `reinforced proposition increments reinforceCount`() {
            val existing = createProposition("Alice likes Kotlin", confidence = 0.6)
            repository.save(existing)

            val newProp = createProposition("Alice enjoys programming in Kotlin", confidence = 0.8)
            val result = realReviser().classifiedToResult(
                newProp,
                listOf(ClassifiedProposition(existing, PropositionRelation.SIMILAR, 0.75, "Related")),
                repository,
            )

            assertTrue(result is RevisionResult.Reinforced)
            assertEquals(1, (result as RevisionResult.Reinforced).revised.reinforceCount)
        }

        @Test
        fun `reinforceCount accumulates across multiple merges`() {
            val existing = createProposition("Alice works at Google", confidence = 0.7)
                .copy(reinforceCount = 3)
            repository.save(existing)

            val newProp = createProposition("Alice is employed at Google", confidence = 0.8)
            val result = realReviser().classifiedToResult(
                newProp,
                listOf(ClassifiedProposition(existing, PropositionRelation.IDENTICAL, 0.95, "Same fact")),
                repository,
            )

            assertTrue(result is RevisionResult.Merged)
            assertEquals(4,(result as RevisionResult.Merged).revised.reinforceCount)
        }
    }

    @Nested
    inner class EntityOverlapFilterTests {

        @Test
        fun `hasEntityOverlap returns true when resolved IDs match`() {
            val reviser = LlmPropositionReviser(
                llmOptions = io.mockk.mockk(),
                ai = io.mockk.mockk(),
            )
            val a = createProposition(
                "Alice works at Google",
                mentions = listOf(
                    EntityMention("Alice", "Person", resolvedId = "entity-1", role = MentionRole.SUBJECT),
                    EntityMention("Google", "Company", resolvedId = "entity-2", role = MentionRole.OBJECT),
                ),
            )
            val b = createProposition(
                "Alice lives in NYC",
                mentions = listOf(
                    EntityMention("Alice", "Person", resolvedId = "entity-1", role = MentionRole.SUBJECT),
                    EntityMention("NYC", "City", resolvedId = "entity-3", role = MentionRole.OBJECT),
                ),
            )
            assertTrue(reviser.hasEntityOverlap(a, b))
        }

        @Test
        fun `hasEntityOverlap returns false when no entities overlap`() {
            val reviser = LlmPropositionReviser(
                llmOptions = io.mockk.mockk(),
                ai = io.mockk.mockk(),
            )
            val a = createProposition(
                "Alice works at Google",
                mentions = listOf(
                    EntityMention("Alice", "Person", resolvedId = "entity-1", role = MentionRole.SUBJECT),
                ),
            )
            val b = createProposition(
                "Bob likes hiking",
                mentions = listOf(
                    EntityMention("Bob", "Person", resolvedId = "entity-99", role = MentionRole.SUBJECT),
                ),
            )
            assertFalse(reviser.hasEntityOverlap(a, b))
        }

        @Test
        fun `hasEntityOverlap falls back to span match when no resolved IDs`() {
            val reviser = LlmPropositionReviser(
                llmOptions = io.mockk.mockk(),
                ai = io.mockk.mockk(),
            )
            val a = createProposition(
                "Alice works at Google",
                mentions = listOf(EntityMention("Alice", "Person")),
            )
            val b = createProposition(
                "Alice likes hiking",
                mentions = listOf(EntityMention("alice", "Person")), // lowercase
            )
            assertTrue(reviser.hasEntityOverlap(a, b))
        }

        @Test
        fun `hasEntityOverlap returns true when either has no mentions`() {
            val reviser = LlmPropositionReviser(
                llmOptions = io.mockk.mockk(),
                ai = io.mockk.mockk(),
            )
            val withMentions = createProposition(
                "Alice works at Google",
                mentions = listOf(EntityMention("Alice", "Person", resolvedId = "entity-1")),
            )
            val withoutMentions = createProposition("Something happened")
            assertTrue(reviser.hasEntityOverlap(withMentions, withoutMentions))
            assertTrue(reviser.hasEntityOverlap(withoutMentions, withMentions))
        }

        @Test
        fun `retrieveAndFastPath filters out candidates with no entity overlap`() {
            val repository = TestPropositionRepository(defaultScore = 0.8)
            val reviser = LlmPropositionReviser(
                llmOptions = io.mockk.mockk(),
                ai = io.mockk.mockk(),
                autoMergeThreshold = 1.1, // disable auto-merge
            )

            // Existing proposition about Bob
            val existing = createProposition(
                "Bob is a designer",
                mentions = listOf(EntityMention("Bob", "Person", resolvedId = "bob-1", role = MentionRole.SUBJECT)),
            )
            repository.save(existing)

            // New proposition about Alice — no entity overlap with Bob
            val newProp = createProposition(
                "Alice is an engineer",
                mentions = listOf(EntityMention("Alice", "Person", resolvedId = "alice-1", role = MentionRole.SUBJECT)),
            )

            val result = reviser.retrieveAndFastPath(newProp, repository)

            // Should be New because entity-overlap filter eliminated the only candidate
            assertTrue(result is RevisionResult.New, "Expected New but got ${result::class.simpleName}")
        }

        @Test
        fun `retrieveAndFastPath keeps candidates with entity overlap`() {
            val repository = TestPropositionRepository(defaultScore = 0.8)
            val reviser = LlmPropositionReviser(
                llmOptions = io.mockk.mockk(),
                ai = io.mockk.mockk(),
                autoMergeThreshold = 1.1, // disable auto-merge
            )

            // Existing proposition about Alice
            val existing = createProposition(
                "Alice is a designer",
                mentions = listOf(EntityMention("Alice", "Person", resolvedId = "alice-1", role = MentionRole.SUBJECT)),
            )
            repository.save(existing)

            // New proposition also about Alice — entity overlap exists
            val newProp = createProposition(
                "Alice is an engineer",
                mentions = listOf(EntityMention("Alice", "Person", resolvedId = "alice-1", role = MentionRole.SUBJECT)),
            )

            val result = reviser.retrieveAndFastPath(newProp, repository)

            // Should be PendingClassification because entity overlap keeps the candidate
            assertTrue(result is PendingClassification, "Expected PendingClassification but got ${result::class.simpleName}")
            assertEquals(1, (result as PendingClassification).candidates.size)
        }

        @Test
        fun `retrieveAndFastPath skips filter when new proposition has no mentions`() {
            val repository = TestPropositionRepository(defaultScore = 0.8)
            val reviser = LlmPropositionReviser(
                llmOptions = io.mockk.mockk(),
                ai = io.mockk.mockk(),
                autoMergeThreshold = 1.1, // disable auto-merge
            )

            val existing = createProposition(
                "Bob is a designer",
                mentions = listOf(EntityMention("Bob", "Person", resolvedId = "bob-1")),
            )
            repository.save(existing)

            // New proposition with no mentions — filter should be bypassed
            val newProp = createProposition("Something about design")

            val result = reviser.retrieveAndFastPath(newProp, repository)

            // Should be PendingClassification (filter bypassed, candidate kept)
            assertTrue(result is PendingClassification, "Expected PendingClassification but got ${result::class.simpleName}")
        }

        @Test
        fun `entity overlap filter can be disabled`() {
            val repository = TestPropositionRepository(defaultScore = 0.8)
            val reviser = LlmPropositionReviser(
                llmOptions = io.mockk.mockk(),
                ai = io.mockk.mockk(),
                autoMergeThreshold = 1.1, // disable auto-merge
                entityOverlapFilter = false,
            )

            // Different entities — would be filtered if enabled
            val existing = createProposition(
                "Bob is a designer",
                mentions = listOf(EntityMention("Bob", "Person", resolvedId = "bob-1")),
            )
            repository.save(existing)

            val newProp = createProposition(
                "Alice is an engineer",
                mentions = listOf(EntityMention("Alice", "Person", resolvedId = "alice-1")),
            )

            val result = reviser.retrieveAndFastPath(newProp, repository)

            // Filter disabled — should pass through to PendingClassification
            assertTrue(result is PendingClassification, "Expected PendingClassification but got ${result::class.simpleName}")
        }
    }

    @Nested
    inner class CanonicalTextDedupTests {

        private lateinit var repository: TestPropositionRepository

        @BeforeEach
        fun setup() {
            // Score below similarity threshold (0.5) so vector search returns empty
            repository = TestPropositionRepository(defaultScore = 0.3)
        }

        @Test
        fun `exact duplicate is merged even when vector search returns empty`() {
            val existing = createProposition("Alice is a software engineer", confidence = 0.7)
            repository.save(existing)

            val reviser = LlmPropositionReviser(
                llmOptions = io.mockk.mockk(),
                ai = io.mockk.mockk(),
            )

            val newProp = createProposition("Alice is a software engineer", confidence = 0.8)
            val result = reviser.retrieveAndFastPath(newProp, repository)

            assertTrue(result is RevisionResult.Merged, "Expected Merged but got ${result::class.simpleName}")
            val merged = result as RevisionResult.Merged
            assertEquals(existing.id, merged.original.id)
            assertTrue(merged.revised.confidence > existing.confidence)
        }

        @Test
        fun `canonical match ignores punctuation and case`() {
            val existing = createProposition("Alice is a software engineer.", confidence = 0.7)
            repository.save(existing)

            val reviser = LlmPropositionReviser(
                llmOptions = io.mockk.mockk(),
                ai = io.mockk.mockk(),
            )

            val newProp = createProposition("Alice is a Software Engineer", confidence = 0.8)
            val result = reviser.retrieveAndFastPath(newProp, repository)

            assertTrue(result is RevisionResult.Merged, "Expected Merged but got ${result::class.simpleName}")
        }

        @Test
        fun `different text is not merged when vector search is empty`() {
            val existing = createProposition("Alice is a software engineer", confidence = 0.7)
            repository.save(existing)

            val reviser = LlmPropositionReviser(
                llmOptions = io.mockk.mockk(),
                ai = io.mockk.mockk(),
            )

            val newProp = createProposition("Bob is a designer", confidence = 0.8)
            val result = reviser.retrieveAndFastPath(newProp, repository)

            assertTrue(result is RevisionResult.New, "Expected New but got ${result::class.simpleName}")
        }

        @Test
        fun `two different Japanese propositions are not merged by the canonical match`() {
            repository.save(createProposition("田中さんは東京に住んでいる", confidence = 0.7))
            val reviser = LlmPropositionReviser(llmOptions = io.mockk.mockk(), ai = io.mockk.mockk())

            val result = reviser.retrieveAndFastPath(createProposition("佐藤さんは大阪で働いている", confidence = 0.8), repository)

            assertTrue(result is RevisionResult.New, "Expected New but got ${result::class.simpleName}")
        }

        @Test
        fun `the canonical match keeps umlauts, so Jörg and Jürg are different people`() {
            repository.save(createProposition("Jörg zahlt die Rechnung", confidence = 0.7))
            val reviser = LlmPropositionReviser(llmOptions = io.mockk.mockk(), ai = io.mockk.mockk())

            val result = reviser.retrieveAndFastPath(createProposition("Jürg zahlt die Rechnung", confidence = 0.8), repository)

            assertTrue(result is RevisionResult.New, "Expected New but got ${result::class.simpleName}")
        }

        @Test
        fun `the canonical match finds the same Japanese words without their punctuation`() {
            repository.save(createProposition("田中さんは東京に住んでいる。", confidence = 0.7))
            val reviser = LlmPropositionReviser(llmOptions = io.mockk.mockk(), ai = io.mockk.mockk())

            val result = reviser.retrieveAndFastPath(createProposition("田中さんは東京に住んでいる", confidence = 0.8), repository)

            assertTrue(result is RevisionResult.Merged, "Expected Merged but got ${result::class.simpleName}")
        }

        @Test
        fun `canonical match only checks same context`() {
            val existing = createProposition("Alice is a software engineer", confidence = 0.7)
            repository.save(existing)

            val reviser = LlmPropositionReviser(
                llmOptions = io.mockk.mockk(),
                ai = io.mockk.mockk(),
            )

            // Different context
            val newProp = Proposition(
                contextId = com.embabel.agent.core.ContextId("other-context"),
                text = "Alice is a software engineer",
                mentions = emptyList(),
                confidence = 0.8,
            )
            val result = reviser.retrieveAndFastPath(newProp, repository)

            assertTrue(result is RevisionResult.New, "Expected New for different context but got ${result::class.simpleName}")
        }
    }

    @Nested
    inner class BatchClassificationTests {

        @Test
        fun `batch response data classes are properly structured`() {
            val item = ClassificationItem(
                propositionId = "0",  // integer index, not UUID
                relation = "IDENTICAL",
                similarity = 0.95,
                reasoning = "Same fact"
            )
            val propClassifications = PropositionClassifications(
                propositionIndex = 0,
                classifications = listOf(item),
            )
            val response = BatchClassificationResponse(
                propositions = listOf(propClassifications),
            )

            assertEquals(1, response.propositions.size)
            assertEquals(0, response.propositions[0].propositionIndex)
            assertEquals(1, response.propositions[0].classifications.size)
            assertEquals("0", response.propositions[0].classifications[0].propositionId)
        }

        /**
         * Builds a real reviser whose model call answers every batch classification with [response].
         *
         * @param response the batch classification the stubbed model returns
         * @return a reviser wired to that stubbed model
         */
        private fun batchReviser(response: BatchClassificationResponse): LlmPropositionReviser {
            val mockAi = mockk<Ai>()
            val mockPromptRunner = mockk<PromptRunner>()
            val mockCreating = mockk<PromptRunner.Creating<BatchClassificationResponse>>()

            every { mockAi.withLlm(any<LlmOptions>()) } returns mockPromptRunner
            every { mockPromptRunner.withId(any()) } returns mockPromptRunner
            every { mockPromptRunner.creating(BatchClassificationResponse::class.java) } returns mockCreating
            every { mockCreating.fromTemplate(any(), any()) } returns response

            return LlmPropositionReviser(llmOptions = LlmOptions(), ai = mockAi)
        }

        @Test
        fun `batch classification maps results back in order`() {
            val repository = TestPropositionRepository(defaultScore = 0.7)
            val reviser = batchReviser(
                BatchClassificationResponse(
                    listOf(
                        PropositionClassifications(0, listOf(ClassificationItem("0", "IDENTICAL", 0.95, "Same"))),
                        PropositionClassifications(1, listOf(ClassificationItem("0", "SIMILAR", 0.75, "Related"))),
                    )
                )
            )

            val existing1 = createProposition("Alice is an engineer", confidence = 0.7)
            val existing2 = createProposition("Bob is a designer", confidence = 0.6)
            repository.save(existing1)
            repository.save(existing2)

            val new1 = createProposition("Alice works as an engineer", confidence = 0.8)
            val new2 = createProposition("Bob works in design", confidence = 0.8)

            val results = reviser.classifyBatch(
                listOf(
                    PendingClassification(new1, listOf(existing1)),
                    PendingClassification(new2, listOf(existing2)),
                ),
                repository,
            )

            assertEquals(2, results.size)
            assertTrue(results[0] is RevisionResult.Merged, "First should be merged (IDENTICAL)")
            assertTrue(results[1] is RevisionResult.Reinforced, "Second should be reinforced (SIMILAR)")
        }

        @Test
        fun `batch with no candidates returns new`() {
            val repository = TestPropositionRepository(defaultScore = 0.7)

            val props = listOf(
                createProposition("Alice is an engineer"),
                createProposition("Bob is a designer"),
                createProposition("Charlie is a manager"),
            )

            val results = realReviser().reviseAll(props, repository)

            assertEquals(3, results.size)
            assertTrue(results.all { it is RevisionResult.New })
        }

        @Test
        fun `mixed batch with new and classification results`() {
            val repository = TestPropositionRepository(defaultScore = 0.7)
            val reviser = batchReviser(
                BatchClassificationResponse(
                    listOf(
                        PropositionClassifications(0, listOf(ClassificationItem("0", "UNRELATED", 0.2, "Different topic"))),
                        PropositionClassifications(1, listOf(ClassificationItem("0", "SIMILAR", 0.75, "Related"))),
                    )
                )
            )

            val existing = createProposition("Bob is a designer", confidence = 0.6)
            repository.save(existing)

            val newProps = listOf(
                createProposition("Alice is an engineer", confidence = 0.8),
                createProposition("Bob works in design", confidence = 0.8),
            )

            val results = reviser.reviseAll(newProps, repository)

            assertEquals(2, results.size)
            assertTrue(results[0] is RevisionResult.New, "First should be new (UNRELATED)")
            assertTrue(results[1] is RevisionResult.Reinforced, "Second should be reinforced (SIMILAR)")
        }

        /**
         * A model that answers each batch prompt with [answer] for the items it is asked about, and a
         * single classification with no relation; it counts both kinds of call in [calls].
         */
        private fun countingAi(
            calls: MutableList<Int>,
            answer: (asked: Int) -> List<PropositionClassifications>,
        ): Ai {
            val one = mockk<PromptRunner.Creating<ClassificationResponse>>()
            every { one.fromTemplate(any(), any()) } answers {
                calls.add(1)
                ClassificationResponse(emptyList())
            }
            val batch = mockk<PromptRunner.Creating<BatchClassificationResponse>>()
            every { batch.fromTemplate(any(), any()) } answers {
                val asked = (secondArg<Map<String, Any>>()["items"] as List<*>).size
                calls.add(asked)
                BatchClassificationResponse(answer(asked))
            }
            val runner = mockk<PromptRunner>()
            every { runner.withId(any()) } returns runner
            every { runner.creating(ClassificationResponse::class.java) } returns one
            every { runner.creating(BatchClassificationResponse::class.java) } returns batch
            return mockk<Ai>().also { every { it.withLlm(any<LlmOptions>()) } returns runner }
        }

        @Test
        fun `ten unrelated propositions are classified in one call, their results in input order`() {
            val repository = TestPropositionRepository(defaultScore = 0.7)
            repository.save(createProposition("Bob is a designer", confidence = 0.6))
            val calls = mutableListOf<Int>()
            val reviser = LlmPropositionReviser(
                llmOptions = LlmOptions(),
                ai = countingAi(calls) { asked -> (0 until asked).map { PropositionClassifications(it, emptyList()) } },
            )
            val props = (1..10).map { createProposition("Person $it works on project $it") }

            val results = reviser.reviseAll(props, repository)

            assertEquals(listOf(10), calls, "one batch call for all ten")
            assertEquals(props.map { it.id }, results.map { (it as RevisionResult.New).proposition.id })
        }

        @Test
        fun `a proposition the batch model left unanswered is found by its words, as revise would find it`() {
            val repository = TestPropositionRepository(defaultScore = 0.7)
            repository.save(createProposition("Bob is a designer", confidence = 0.6))
            val calls = mutableListOf<Int>()
            // The batch answers only the second item; the first gets no answer and is kept as new.
            val reviser = LlmPropositionReviser(
                llmOptions = LlmOptions(),
                ai = countingAi(calls) { asked -> (1 until asked).map { PropositionClassifications(it, emptyList()) } },
            )
            val text = "Jonas Weber schlägt Malerbetrieb Nord vor."
            val proposed = createProposition(text).copy(standing = com.embabel.dice.proposition.PropositionStanding.PROPOSED)
            val agreed = createProposition(text).copy(standing = com.embabel.dice.proposition.PropositionStanding.AGREED)

            val results = reviser.reviseAll(listOf(proposed, createProposition("Ada books for three"), agreed), repository)

            assertTrue(results[0] is RevisionResult.New, "first: ${results[0]}")
            // The later standing of the same words finds the unanswered one and is linked to it.
            val linked = results[2]
            assertTrue(
                linked is RevisionResult.Contradicted && linked.original.id == proposed.id,
                "the later standing should be linked to the earlier one: $linked",
            )
        }

        @Test
        fun `a batch that fails part way leaves no proposition of its own visible in the run view`() {
            val repository = TestPropositionRepository(defaultScore = 0.7)
            val stored = repository.save(createProposition("Bob is a designer", confidence = 0.6))
            // Only "Bob works in design" finds the stored one, so "Alice" is new on the fast path first.
            val searchable = object : PropositionRepository by repository {
                override fun findSimilarWithScores(
                    request: TextSimilaritySearchRequest,
                ): List<SimilarityResult<Proposition>> =
                    if (request.query == "Bob works in design") listOf(SimilarityResult(stored, 0.7)) else emptyList()

                override fun findSimilarWithScores(
                    request: TextSimilaritySearchRequest,
                    query: com.embabel.dice.proposition.PropositionQuery,
                ): List<SimilarityResult<Proposition>> = findSimilarWithScores(request)
            }
            val view = InRunPropositions.over(searchable)
            val failing = mockk<Ai>().also { every { it.withLlm(any<LlmOptions>()) } throws IllegalStateException("model down") }
            val reviser = LlmPropositionReviser(llmOptions = LlmOptions(), ai = failing)
            val alice = createProposition("Alice is an engineer")

            assertThrows(IllegalStateException::class.java) {
                reviser.reviseAll(listOf(alice, createProposition("Bob works in design")), view)
            }

            assertNull(view.findById(alice.id))
            assertEquals(listOf(stored.id), view.query(com.embabel.dice.proposition.PropositionQuery(contextId = testContextId)).map { it.id })
        }
    }

    @Nested
    inner class TrustAndConflictWiringTests {

        private val trustKey = com.embabel.dice.common.DiceMetadataKeys.TRUST_SCORE

        private fun Proposition.trustScore(): Any? = metadata[trustKey]

        @Test
        fun `default reviser writes no trust score on new or merged results`() {
            val repository = TestPropositionRepository(defaultScore = 0.3)
            val existing = createProposition("Alice is a software engineer", confidence = 0.7)
            repository.save(existing)

            val reviser = LlmPropositionReviser(
                llmOptions = io.mockk.mockk(),
                ai = io.mockk.mockk(),
            )

            val mergedResult = reviser.retrieveAndFastPath(
                createProposition("Alice is a software engineer", confidence = 0.8),
                repository,
            )
            assertTrue(mergedResult is RevisionResult.Merged)
            assertNull((mergedResult as RevisionResult.Merged).revised.trustScore())

            val newResult = reviser.retrieveAndFastPath(
                createProposition("Bob is a designer", confidence = 0.8),
                repository,
            )
            assertTrue(newResult is RevisionResult.New)
            assertNull((newResult as RevisionResult.New).proposition.trustScore())
        }

        @Test
        fun `wired scorer caches trust score on new merged reinforced and generalized but not contradicted`() {
            val repository = TestPropositionRepository(defaultScore = 0.3)
            val existing = createProposition("Alice is a software engineer", confidence = 0.7)
            repository.save(existing)

            val reviser = LlmPropositionReviser(
                llmOptions = io.mockk.mockk(),
                ai = io.mockk.mockk(),
            ).withTrustScorer { _, _, _ -> 0.8 }

            // Merged via canonical fast path
            val mergedResult = reviser.retrieveAndFastPath(
                createProposition("Alice is a software engineer", confidence = 0.8),
                repository,
            )
            assertTrue(mergedResult is RevisionResult.Merged)
            assertEquals(0.8, (mergedResult as RevisionResult.Merged).revised.trustScore())

            // New via no match
            val newResult = reviser.retrieveAndFastPath(
                createProposition("Charlie is a manager", confidence = 0.8),
                repository,
            )
            assertTrue(newResult is RevisionResult.New)
            assertEquals(0.8, (newResult as RevisionResult.New).proposition.trustScore())

            // Reinforced via classified path
            val reinforcedResult = reviser.classifiedToResult(
                createProposition("Alice works as a software engineer", confidence = 0.8),
                listOf(ClassifiedProposition(existing, PropositionRelation.SIMILAR, 0.8, "Related")),
                repository,
            )
            assertTrue(reinforcedResult is RevisionResult.Reinforced)
            assertEquals(0.8, (reinforcedResult as RevisionResult.Reinforced).revised.trustScore())

            // Generalized via classified path — the new abstraction is retained, so it is scored too
            val generalizedResult = reviser.classifiedToResult(
                createProposition("Engineers write software", confidence = 0.8),
                listOf(ClassifiedProposition(existing, PropositionRelation.GENERALIZES, 0.6, "Abstraction")),
                repository,
            )
            assertTrue(generalizedResult is RevisionResult.Generalized)
            assertEquals(0.8, (generalizedResult as RevisionResult.Generalized).proposition.trustScore())

            // Contradicted via classified path — must NOT carry a trust score
            val contradictedResult = reviser.classifiedToResult(
                createProposition("Alice is unemployed", confidence = 0.9),
                listOf(ClassifiedProposition(existing, PropositionRelation.CONTRADICTORY, 0.1, "Opposite")),
                repository,
            )
            assertTrue(contradictedResult is RevisionResult.Contradicted)
            assertNull((contradictedResult as RevisionResult.Contradicted).original.trustScore())
        }

        @Test
        fun `scoring leaves the decay anchor untouched`() {
            val repository = TestPropositionRepository(defaultScore = 0.3)

            val reviser = LlmPropositionReviser(
                llmOptions = io.mockk.mockk(),
                ai = io.mockk.mockk(),
            ).withTrustScorer { _, _, _ -> 0.42 }

            val input = createProposition("Dana lives in Berlin", confidence = 0.8)
            val anchorBefore = input.contentRevised

            val result = reviser.retrieveAndFastPath(input, repository)
            assertTrue(result is RevisionResult.New)
            val scored = (result as RevisionResult.New).proposition
            assertEquals(0.42, scored.trustScore())
            assertEquals(anchorBefore, scored.contentRevised)
        }

        @Test
        fun `scoring advances the admin metadata clock as a metadata-only touch`() {
            val repository = TestPropositionRepository(defaultScore = 0.3)

            val reviser = LlmPropositionReviser(
                llmOptions = io.mockk.mockk(),
                ai = io.mockk.mockk(),
            ).withTrustScorer { _, _, _ -> 0.42 }

            // Anchor the input firmly in the past so the metadata touch is observably later.
            val past = java.time.Instant.parse("2020-01-01T00:00:00Z")
            val input = createProposition("Erin lives in Oslo", confidence = 0.8)
                .copy(contentRevised = past, metadataRevised = past)

            val result = reviser.retrieveAndFastPath(input, repository)
            assertTrue(result is RevisionResult.New)
            val scored = (result as RevisionResult.New).proposition

            // The trust write is an administrative touch: it must advance metadataRevised,
            // never re-anchor the decay clock (contentRevised). Asserting only that
            // contentRevised is preserved would also pass a regression that wrote trust via
            // a plain copy() that left metadataRevised stale.
            assertEquals(0.42, scored.trustScore())
            assertEquals(past, scored.contentRevised, "decay clock must be preserved")
            assertTrue(
                scored.metadataRevised.isAfter(past),
                "trust write must advance metadataRevised (admin touch), got ${scored.metadataRevised}",
            )
        }

        @Test
        fun `wired conflict detector populates conflict type while default stays contradiction`() {
            val repository = TestPropositionRepository(defaultScore = 0.3)
            val existing = createProposition("Alice works at Acme", confidence = 0.8)
            repository.save(existing)

            val candidates =
                listOf(ClassifiedProposition(existing, PropositionRelation.CONTRADICTORY, 0.1, "Opposite"))
            val incoming = createProposition("Alice works at Globex", confidence = 0.9)

            val defaultReviser = LlmPropositionReviser(
                llmOptions = io.mockk.mockk(),
                ai = io.mockk.mockk(),
            )
            val defaultResult = defaultReviser.classifiedToResult(incoming, candidates, repository)
            assertTrue(defaultResult is RevisionResult.Contradicted)
            assertEquals(
                ConflictType.Contradiction,
                (defaultResult as RevisionResult.Contradicted).conflictType,
            )

            val wiredReviser = defaultReviser.withConflictDetector { _, _ -> ConflictType.WorldProgression }
            val wiredResult = wiredReviser.classifiedToResult(incoming, candidates, repository)
            assertTrue(wiredResult is RevisionResult.Contradicted)
            assertEquals(
                ConflictType.WorldProgression,
                (wiredResult as RevisionResult.Contradicted).conflictType,
            )
        }
    }

    /**
     * The real reviser unions provenance when it folds a new proposition into an existing one.
     * Driven through the canonical-text-match fast path (identical text), so no LLM or embedding
     * call is needed — the merge runs exactly as it does in production.
     */
    @Nested
    inner class ProvenanceUnionTests {

        @Test
        fun `merging unions the provenance entries from both propositions`() {
            val repository = TestPropositionRepository()
            val locA = UriLocator("https://example.com/a")
            val existing = createProposition("Alice is a software engineer")
                .withProvenanceEntries(listOf(ProvenanceEntry(locA, chunkId = "chunk-a")))
            repository.save(existing)

            val locB = UriLocator("https://example.com/b")
            val incoming = createProposition("Alice is a software engineer") // identical text -> canonical match
                .withProvenanceEntries(listOf(ProvenanceEntry(locB, chunkId = "chunk-b")))

            val result = realReviser().revise(incoming, repository)

            assertTrue(result is RevisionResult.Merged, "identical text merges")
            val merged = (result as RevisionResult.Merged).revised
            val locators = merged.provenanceEntries.map { it.locator }
            assertTrue(locA in locators, "keeps the existing source")
            assertTrue(locB in locators, "adds the new source")
            assertEquals(2, merged.provenanceEntries.size)
        }

        @Test
        fun `merging deduplicates identical provenance entries`() {
            val repository = TestPropositionRepository()
            val entry = ProvenanceEntry(UriLocator("https://example.com/same"), chunkId = "chunk-same")
            repository.save(createProposition("Bob likes hiking").withProvenanceEntries(listOf(entry)))

            val incoming = createProposition("Bob likes hiking").withProvenanceEntries(listOf(entry))
            val result = realReviser().revise(incoming, repository) as RevisionResult.Merged

            assertEquals(1, result.revised.provenanceEntries.size, "the same entry is not duplicated")
        }

        @Test
        fun `reinforcing unions the provenance entries from both propositions`() {
            val repository = TestPropositionRepository()
            val locA = UriLocator("https://example.com/a")
            val existing = createProposition("Alice is a developer")
                .withProvenanceEntries(listOf(ProvenanceEntry(locA, chunkId = "chunk-a")))
            repository.save(existing)

            val locB = UriLocator("https://example.com/b")
            val incoming = createProposition("Alice works as a software engineer")
                .withProvenanceEntries(listOf(ProvenanceEntry(locB, chunkId = "chunk-b")))

            // Drive the SIMILAR -> reinforce path directly, bypassing LLM classification, so this
            // covers reinforceProposition's provenance union (the Merged tests cover only the merge path).
            val result = realReviser().classifiedToResult(
                incoming,
                listOf(ClassifiedProposition(existing, PropositionRelation.SIMILAR, 0.9, "Related")),
                repository,
            )

            assertTrue(result is RevisionResult.Reinforced, "a strong SIMILAR match reinforces")
            val reinforced = (result as RevisionResult.Reinforced).revised
            val locators = reinforced.provenanceEntries.map { it.locator }
            assertTrue(locA in locators, "keeps the existing source")
            assertTrue(locB in locators, "adds the reinforcing source")
            assertEquals(2, reinforced.provenanceEntries.size)
        }
    }

    /**
     * The real reviser records a content revision on every proposition whose confidence it changes.
     * Classification results are passed in directly, so no model call is made.
     */
    @Nested
    inner class ContentRevisionRecordTests {

        private val reviser = LlmPropositionReviser(llmOptions = io.mockk.mockk(), ai = io.mockk.mockk())

        @Test
        fun `a merged proposition records its content revision`() {
            val existing = createProposition("Alice is a software engineer", confidence = 0.7)
            val incoming = createProposition("Alice is a software engineer", confidence = 0.8)

            val result = reviser.classifiedToResult(
                incoming,
                listOf(ClassifiedProposition(existing, PropositionRelation.IDENTICAL, 0.95, "Same meaning")),
                TestPropositionRepository(),
            )

            val merged = (result as RevisionResult.Merged).revised
            assertEquals(merged.contentRevised.toString(), merged.metadata[DiceMetadataKeys.CONTENT_REVISED])
            assertEquals(merged.contentRevised, merged.lastContentRevision)
        }

        @Test
        fun `a merge that leaves the confidence at its cap records no new revision`() {
            val revisedAt = java.time.Instant.parse("2020-06-01T00:00:00Z")
            val existing = createProposition("Alice is a software engineer", confidence = 0.99)
                .withMetadataValue(DiceMetadataKeys.CONTENT_REVISED, revisedAt.toString())
            val incoming = createProposition("Alice is a software engineer", confidence = 0.8)

            val result = reviser.classifiedToResult(
                incoming,
                listOf(ClassifiedProposition(existing, PropositionRelation.IDENTICAL, 0.95, "Same meaning")),
                TestPropositionRepository(),
            )

            val merged = (result as RevisionResult.Merged).revised
            assertEquals(0.99, merged.confidence, 1e-9)
            assertEquals(revisedAt, merged.lastContentRevision)
        }

        @Test
        fun `a contradicted original records its content revision`() {
            val existing = createProposition("Alice prefers Java", confidence = 0.8)
            val incoming = createProposition("Alice prefers Kotlin over Java", confidence = 0.9)

            val result = reviser.classifiedToResult(
                incoming,
                listOf(ClassifiedProposition(existing, PropositionRelation.CONTRADICTORY, 0.1, "Opposite preference")),
                TestPropositionRepository(),
            )

            val original = (result as RevisionResult.Contradicted).original
            assertEquals(original.contentRevised, original.lastContentRevision)
        }

        @Test
        fun `a pinned original of a contradiction records no content revision`() {
            val existing = createProposition("Alice prefers Java", confidence = 0.8).withPinned(true)
            val incoming = createProposition("Alice prefers Kotlin over Java", confidence = 0.9)

            val result = reviser.classifiedToResult(
                incoming,
                listOf(ClassifiedProposition(existing, PropositionRelation.CONTRADICTORY, 0.1, "Opposite preference")),
                TestPropositionRepository(),
            )

            val original = (result as RevisionResult.Contradicted).original
            assertEquals(existing, original)
            assertNull(original.lastContentRevision)
        }
    }

    /**
     * A real reviser with no model behind it. Any LLM or embedding call on it throws, so the
     * tests that use it only reach the classification rules.
     *
     * @return a reviser built from mocked LLM options and a mocked AI
     */
    private fun realReviser() = LlmPropositionReviser(
        llmOptions = io.mockk.mockk(),
        ai = io.mockk.mockk(),
    )

    private fun createProposition(
        text: String,
        confidence: Double = 0.8,
        decay: Double = 0.1,
        mentions: List<EntityMention> = emptyList(),
    ) = Proposition(
        contextId = testContextId,
        text = text,
        mentions = mentions,
        confidence = confidence,
        decay = decay,
    )
}

/**
 * In-memory proposition repository for tests — no embedding service required.
 * @param defaultScore similarity score returned for every stored proposition
 */
class TestPropositionRepository(
    private val defaultScore: Double = 0.8,
) : PropositionRepository {
    private val propositions = ConcurrentHashMap<String, Proposition>()

    /** Per-proposition-text score overrides, matched against stored proposition text. */
    val scoreOverrides = mutableMapOf<String, Double>()

    override fun save(proposition: Proposition): Proposition {
        propositions[proposition.id] = proposition
        return proposition
    }

    override val luceneSyntaxNotes: String
        get() = "not supported"

    override fun findById(id: String): Proposition? = propositions[id]

    override fun findByEntity(entityIdentifier: RetrievableIdentifier): List<Proposition> =
        propositions.values.filter { prop ->
            prop.mentions.any { it.resolvedId == entityIdentifier.id }
        }

    override fun findSimilar(request: TextSimilaritySearchRequest): List<Proposition> =
        propositions.values.toList().take(request.topK)

    override fun findSimilarWithScores(
        request: TextSimilaritySearchRequest,
    ): List<SimilarityResult<Proposition>> =
        propositions.values
            .map { SimilarityResult(match = it, score = scoreOverrides[it.text] ?: defaultScore) }
            .filter { it.score >= request.similarityThreshold }
            .sortedByDescending { it.score }
            .take(request.topK)

    override fun findByStatus(status: PropositionStatus): List<Proposition> =
        propositions.values.filter { it.status == status }

    override fun findByGrounding(chunkId: String): List<Proposition> =
        propositions.values.filter { chunkId in it.grounding }

    override fun findByMinLevel(minLevel: Int): List<Proposition> =
        propositions.values.filter { it.level >= minLevel }

    override fun findByContextId(contextId: com.embabel.agent.core.ContextId): List<Proposition> =
        propositions.values.filter { it.contextId == contextId }

    override fun findAll(): List<Proposition> = propositions.values.toList()

    override fun delete(id: String): Boolean = propositions.remove(id) != null

    override fun count(): Int = propositions.size

    fun clear() = propositions.clear()
}
