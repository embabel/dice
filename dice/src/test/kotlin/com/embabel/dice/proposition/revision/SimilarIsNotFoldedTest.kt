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

import com.embabel.agent.core.ContextId
import com.embabel.dice.common.DiceMetadataKeys
import com.embabel.dice.proposition.EntityMention
import com.embabel.dice.proposition.MentionRole
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.store.JsonFilePropositionRepository
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * A SIMILAR answer is a different claim on the same topic: the reviser keeps both and links them.
 * Only an IDENTICAL answer, or the same words, folds, and then only when both name the same
 * entities, numbers and dates and agree on negation.
 */
class SimilarIsNotFoldedTest {

    private val context = ContextId("similar-context")

    private fun reviser() = LlmPropositionReviser(llmOptions = io.mockk.mockk(), ai = io.mockk.mockk())

    private fun proposition(text: String, vararg mentions: EntityMention) = Proposition(
        contextId = context,
        text = text,
        mentions = mentions.toList(),
        confidence = 0.8,
        grounding = listOf("chunk-${text.hashCode()}"),
    )

    private fun mention(span: String, id: String, role: MentionRole = MentionRole.SUBJECT) =
        EntityMention(span = span, type = "Thing", resolvedId = id, role = role)

    private fun classified(
        stored: Proposition,
        new: Proposition,
        relation: PropositionRelation,
        similarity: Double = 0.9,
        repository: TestPropositionRepository = TestPropositionRepository().also { it.save(stored) },
    ): RevisionResult = reviser().classifiedToResult(
        new,
        listOf(ClassifiedProposition(stored, relation, similarity, "test")),
        repository,
    )

    /** The issue's rows: new, stored. Each pair is two claims. */
    private val rows = listOf(
        "Alice will send the contract on Friday" to "Alice sent the contract",
        "Bob approved the budget" to "Bob approved the hiring plan",
        "The meeting moved to Tuesday" to "The meeting is on Monday",
    )

    @Nested
    inner class SimilarAnswers {

        @Test
        fun `each similar row stays two propositions, linked`() {
            for ((newText, storedText) in rows) {
                val stored = proposition(storedText)
                val repository = TestPropositionRepository().also { it.save(stored) }
                val new = proposition(newText)

                val result = classified(stored, new, PropositionRelation.SIMILAR, repository = repository)

                val kept = assertInstanceOf(RevisionResult.New::class.java, result, newText).proposition
                assertEquals(newText, kept.text)
                assertEquals(listOf(stored.id), kept.metadata[DiceMetadataKeys.SIMILAR_TO], newText)
                repository.save(kept)
                assertEquals(2, repository.count(), newText)
                assertSame(stored, repository.findById(stored.id), "the stored claim is untouched: $storedText")
            }
        }

        @Test
        fun `a similar answer below the similarity floor is new and unlinked`() {
            val (newText, storedText) = rows.first()
            val result = classified(proposition(storedText), proposition(newText), PropositionRelation.SIMILAR, similarity = 0.5)

            val kept = assertInstanceOf(RevisionResult.New::class.java, result).proposition
            assertNull(kept.metadata[DiceMetadataKeys.SIMILAR_TO])
        }

        @Test
        fun `every similar stored claim is linked, most similar first`() {
            val monday = proposition("The meeting is on Monday")
            val room = proposition("The meeting is in room 4")
            val repository = TestPropositionRepository().also { it.save(monday); it.save(room) }
            val new = proposition("The meeting moved to Tuesday")

            val result = reviser().classifiedToResult(
                new,
                listOf(
                    ClassifiedProposition(room, PropositionRelation.SIMILAR, 0.75, "test"),
                    ClassifiedProposition(monday, PropositionRelation.SIMILAR, 0.9, "test"),
                ),
                repository,
            )

            val kept = assertInstanceOf(RevisionResult.New::class.java, result).proposition
            assertEquals(listOf(monday.id, room.id), kept.metadata[DiceMetadataKeys.SIMILAR_TO])
        }

        @Test
        fun `the link survives a save and a reload`(@TempDir dir: Path) {
            val (newText, storedText) = rows.last()
            val stored = proposition(storedText)
            val kept = (classified(stored, proposition(newText), PropositionRelation.SIMILAR) as RevisionResult.New).proposition
            val file = dir.resolve("propositions.json")
            JsonFilePropositionRepository(file).apply { save(stored); save(kept) }

            val reloaded = JsonFilePropositionRepository(file).findById(kept.id)

            assertEquals(listOf(stored.id), reloaded!!.metadata[DiceMetadataKeys.SIMILAR_TO])
        }

        @Test
        fun `ids the new proposition already links are kept, without repeats`() {
            val monday = proposition("The meeting is on Monday")
            val new = proposition("The meeting moved to Tuesday")
                .withMetadataValue(DiceMetadataKeys.SIMILAR_TO, listOf("earlier-id", monday.id))

            val result = classified(monday, new, PropositionRelation.SIMILAR)

            val kept = assertInstanceOf(RevisionResult.New::class.java, result).proposition
            assertEquals(listOf("earlier-id", monday.id), kept.metadata[DiceMetadataKeys.SIMILAR_TO])
        }
    }

    @Nested
    inner class IdenticalAnswers {

        @Test
        fun `a real restatement still merges`() {
            val alice = mention("Alice", "alice")
            val stored = proposition("Alice sent the contract", alice, mention("contract", "contract-1", MentionRole.OBJECT))
            val new = proposition(
                "The contract was sent by Alice",
                mention("contract", "contract-1"),
                mention("Alice", "alice", MentionRole.OBJECT),
            )

            val result = classified(stored, new, PropositionRelation.IDENTICAL)

            val merged = assertInstanceOf(RevisionResult.Merged::class.java, result)
            assertEquals(stored.id, merged.original.id)
            assertEquals("Alice sent the contract", merged.revised.text)
            assertTrue(merged.revised.grounding.containsAll(new.grounding))
        }

        @Test
        fun `a restatement that spells a number as a word still merges`() {
            val result = classified(
                proposition("Alice has 2 cats"),
                proposition("Alice has two cats"),
                PropositionRelation.IDENTICAL,
            )
            assertInstanceOf(RevisionResult.Merged::class.java, result)
        }

        @Test
        fun `rows that differ by a date, a day or an entity do not merge on an identical answer`() {
            val budget = proposition(
                "Bob approved the hiring plan",
                mention("Bob", "bob"),
                mention("hiring plan", "plan-1", MentionRole.OBJECT),
            )
            val plan = proposition(
                "Bob approved the budget",
                mention("Bob", "bob"),
                mention("budget", "budget-1", MentionRole.OBJECT),
            )
            val pairs = listOf(
                proposition("Alice sent the contract") to proposition("Alice will send the contract on Friday"),
                budget to plan,
                proposition("The meeting is on Monday") to proposition("The meeting moved to Tuesday"),
            )
            for ((stored, new) in pairs) {
                val result = classified(stored, new, PropositionRelation.IDENTICAL)

                val kept = assertInstanceOf(RevisionResult.New::class.java, result, new.text).proposition
                assertEquals(listOf(stored.id), kept.metadata[DiceMetadataKeys.SIMILAR_TO], new.text)
            }
        }

        @Test
        fun `a different number blocks an identical answer`() {
            val result = classified(
                proposition("Alice sent 3 contracts"),
                proposition("Alice sent 4 contracts"),
                PropositionRelation.IDENTICAL,
            )
            assertFalse(result is RevisionResult.Merged, "got $result")
        }

        @Test
        fun `a different date blocks an identical answer`() {
            for ((storedText, newText) in listOf(
                "The invoice is due on 5 March" to "The invoice is due on 6 March",
                "The invoice is due in March" to "The invoice is due in April",
                "Alice joined in 2026" to "Alice joined in 2027",
            )) {
                val result = classified(proposition(storedText), proposition(newText), PropositionRelation.IDENTICAL)
                assertFalse(result is RevisionResult.Merged, "$storedText / $newText merged")
            }
        }

        @Test
        fun `a negation blocks an identical answer`() {
            val result = classified(
                proposition("Bob approved the budget"),
                proposition("Bob did not approve the budget"),
                PropositionRelation.IDENTICAL,
            )
            assertFalse(result is RevisionResult.Merged, "got $result")
        }

        @Test
        fun `a blocked identical answer gives way to a mergeable one`() {
            val friday = proposition("The report is due on Friday")
            val repository = TestPropositionRepository().also { it.save(friday) }
            val monday = proposition("The report is due on Monday")
            repository.save(monday)
            val new = proposition("The report's due date is Friday")

            val result = reviser().classifiedToResult(
                new,
                listOf(
                    ClassifiedProposition(monday, PropositionRelation.IDENTICAL, 0.95, "test"),
                    ClassifiedProposition(friday, PropositionRelation.IDENTICAL, 0.95, "test"),
                ),
                repository,
            )

            assertEquals(friday.id, assertInstanceOf(RevisionResult.Merged::class.java, result).original.id)
        }
    }

    @Nested
    inner class FastPaths {

        @Test
        fun `a high embedding score with a different day goes to the classifier`() {
            val repository = TestPropositionRepository(defaultScore = 0.97)
            repository.save(proposition("The meeting is on Monday"))

            val outcome = reviser().retrieveAndFastPath(proposition("The meeting is on Tuesday"), repository)

            assertInstanceOf(PendingClassification::class.java, outcome)
        }

        @Test
        fun `the same words with a different number are not merged`() {
            val repository = TestPropositionRepository(defaultScore = 0.0)
            repository.save(proposition("The fee is 2.5 dollars"))

            val outcome = reviser().retrieveAndFastPath(proposition("The fee is 25 dollars"), repository)

            assertFalse(outcome is RevisionResult.Merged, "got $outcome")
        }

        @Test
        fun `the same words with a negative number are not merged`() {
            val repository = TestPropositionRepository(defaultScore = 0.0)
            repository.save(proposition("The freezer is at 5 degrees"))

            val outcome = reviser().retrieveAndFastPath(proposition("The freezer is at -5 degrees"), repository)

            assertFalse(outcome is RevisionResult.Merged, "got $outcome")
        }

        @Test
        fun `the same words about different entities are not merged`() {
            val repository = TestPropositionRepository(defaultScore = 0.0)
            repository.save(proposition("Alex sent the contract", mention("Alex", "alex-1")))

            val outcome = reviser().retrieveAndFastPath(
                proposition("Alex sent the contract", mention("Alex", "alex-2")),
                repository,
            )

            assertFalse(outcome is RevisionResult.Merged, "got $outcome")
        }

        @Test
        fun `a batch keeps two propositions whose words differ only by a decimal point`() {
            val results = reviser().reviseAll(
                listOf(proposition("The fee is 2.5 dollars"), proposition("The fee is 25 dollars")),
                TestPropositionRepository(defaultScore = 0.0),
            )

            assertEquals(2, results.size)
            assertTrue(results.all { it is RevisionResult.New }, "got $results")
        }
    }
}
