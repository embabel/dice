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
package com.embabel.dice.projection.memory

import com.embabel.agent.core.ContextId
import com.embabel.dice.common.DiceMetadataKeys
import com.embabel.dice.operations.consolidation.ConsolidationPassResult
import com.embabel.dice.operations.consolidation.SessionConsolidationPass
import com.embabel.dice.proposition.EntityMention
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.PropositionStanding
import com.embabel.dice.proposition.PropositionStatus
import com.embabel.dice.proposition.revision.StandingChangeResolver
import com.embabel.dice.proposition.revision.StandingResolution
import com.embabel.dice.temporal.TemporalMetadata
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant

/**
 * Propositions with different standings are different claims, so session consolidation never
 * reinforces one into the other or merges the two. The same words in another standing go through
 * the reviser's standing-change mechanism: stored as their own proposition, linked, resolved by the
 * consolidator's [StandingChangeResolver].
 */
class StandingConsolidationTest {

    private fun proposition(
        id: String,
        standing: PropositionStanding?,
        text: String = "Jonas goes with Malerbetrieb Nord",
        confidence: Double = 0.7,
        observedAt: Instant? = null,
        pinned: Boolean = false,
    ) = Proposition(
        id = id,
        contextId = ContextId("test-context"),
        text = text,
        mentions = listOf(EntityMention("Jonas", "Person", resolvedId = "jonas")),
        confidence = confidence,
        grounding = listOf("g-$id"),
        standing = standing,
        temporal = observedAt?.let { TemporalMetadata(observedAt = it) },
        pinned = pinned,
    )

    private fun Proposition.contradicts() = temporal?.contradicts.orEmpty()
    private fun Proposition.supersedes() = temporal?.supersedes.orEmpty()

    @Test
    fun `a session AGREED with the same words as a stored PROPOSED is not folded into it`() {
        val stored = proposition("stored", PropositionStanding.PROPOSED)
        val session = proposition("session", PropositionStanding.AGREED)

        val result = DefaultMemoryConsolidator().consolidate(listOf(session), listOf(stored))

        assertEquals(emptyList<Proposition>(), result.reinforced, "reinforced")
        assertEquals(emptyList<PropositionMerge>(), result.merged, "merged")
        assertTrue(result.discarded.isEmpty(), "discarded: ${result.discarded}")
    }

    @Test
    fun `left open by default, the session AGREED is stored as its own proposition contradicting the stored PROPOSED`() {
        val stored = proposition("stored", PropositionStanding.PROPOSED)
        val session = proposition("session", PropositionStanding.AGREED)

        val result = DefaultMemoryConsolidator().consolidate(listOf(session), listOf(stored))

        val change = result.standingChanges.single()
        assertEquals("session", change.id)
        assertEquals(PropositionStanding.AGREED, change.standing)
        assertEquals(PropositionStatus.ACTIVE, change.status)
        assertEquals(listOf("stored"), change.contradicts())
        assertEquals(listOf("g-session"), change.grounding, "no evidence moves between the two claims")
        assertEquals("open", change.metadata[DiceMetadataKeys.RESOLVED_BY])
        assertEquals(emptyList<Proposition>(), result.promoted)
        assertEquals(1, result.storedCount)
    }

    @Test
    fun `under NEWEST the newer AGREED holds and the stored PROPOSED is superseded with its standing kept`() {
        val stored = proposition("stored", PropositionStanding.PROPOSED, observedAt = Instant.parse("2026-12-01T00:00:00Z"))
        val session = proposition("session", PropositionStanding.AGREED, observedAt = Instant.parse("2026-12-02T00:00:00Z"))

        val result = DefaultMemoryConsolidator(standingResolver = StandingChangeResolver.NEWEST)
            .consolidate(listOf(session), listOf(stored))

        val byId = result.standingChanges.associateBy { it.id }
        assertEquals(setOf("stored", "session"), byId.keys)
        assertEquals(PropositionStatus.SUPERSEDED, byId.getValue("stored").status)
        assertEquals(PropositionStanding.PROPOSED, byId.getValue("stored").standing)
        assertEquals(stored.confidence, byId.getValue("stored").confidence)
        assertEquals(PropositionStatus.ACTIVE, byId.getValue("session").status)
        assertEquals(listOf("stored"), byId.getValue("session").supersedes())
        assertEquals(emptyList<Proposition>(), result.reinforced)
    }

    @Test
    fun `a pinned stored proposition is never superseded by a standing change`() {
        val stored = proposition("stored", PropositionStanding.PROPOSED, observedAt = Instant.parse("2026-12-01T00:00:00Z"), pinned = true)
        val session = proposition("session", PropositionStanding.AGREED, observedAt = Instant.parse("2026-12-02T00:00:00Z"))

        val result = DefaultMemoryConsolidator(standingResolver = StandingChangeResolver.NEWEST)
            .consolidate(listOf(session), listOf(stored))

        val change = result.standingChanges.single()
        assertEquals("session", change.id)
        assertEquals(listOf("stored"), change.contradicts())
    }

    @Test
    fun `a standing change is stored whatever its confidence, as a reinforcement would be`() {
        val stored = proposition("stored", PropositionStanding.PROPOSED)
        val session = proposition("session", PropositionStanding.AGREED, confidence = 0.1)

        val result = DefaultMemoryConsolidator().consolidate(listOf(session), listOf(stored))

        assertEquals(listOf("session"), result.standingChanges.map { it.id })
        assertEquals(emptyList<Proposition>(), result.discarded)
    }

    @Test
    fun `a later standing in the same session links to the proposition left holding`() {
        val stored = proposition("stored", PropositionStanding.PROPOSED, observedAt = Instant.parse("2026-12-01T00:00:00Z"))
        val agreed = proposition("agreed", PropositionStanding.AGREED, observedAt = Instant.parse("2026-12-02T00:00:00Z"))
        val done = proposition("done", PropositionStanding.DONE, observedAt = Instant.parse("2026-12-03T00:00:00Z"))

        val result = DefaultMemoryConsolidator(standingResolver = StandingChangeResolver.NEWEST)
            .consolidate(listOf(agreed, done), listOf(stored))

        val byId = result.standingChanges.associateBy { it.id }
        assertEquals(setOf("stored", "agreed", "done"), byId.keys, "one entry each")
        assertEquals(PropositionStatus.SUPERSEDED, byId.getValue("stored").status)
        assertEquals(PropositionStatus.SUPERSEDED, byId.getValue("agreed").status)
        assertEquals(listOf("stored"), byId.getValue("agreed").supersedes())
        assertEquals(PropositionStatus.ACTIVE, byId.getValue("done").status)
        assertEquals(listOf("agreed"), byId.getValue("done").supersedes())
    }

    @Test
    fun `a session proposition reinforces the stored one of its own standing, not one of another`() {
        val proposed = proposition("proposed", PropositionStanding.PROPOSED)
        val agreed = proposition("agreed", PropositionStanding.AGREED)
        val session = proposition("session", PropositionStanding.AGREED)

        val result = DefaultMemoryConsolidator().consolidate(listOf(session), listOf(proposed, agreed))

        assertEquals(listOf("agreed"), result.reinforced.map { it.id })
        assertEquals(emptyList<Proposition>(), result.standingChanges)
    }

    @Test
    fun `similar words in another standing are not merged and the session proposition is kept as its own`() {
        val stored = proposition("stored", PropositionStanding.PROPOSED, text = "Jonas goes with Malerbetrieb Nord")
        // Similar enough to merge in one standing (0.86), not the same words.
        val session = proposition("session", PropositionStanding.AGREED, text = "Jonas goes with Malerbetrieb Nord GmbH")

        val result = DefaultMemoryConsolidator().consolidate(listOf(session), listOf(stored))

        assertEquals(emptyList<PropositionMerge>(), result.merged)
        assertEquals(emptyList<Proposition>(), result.standingChanges)
        assertEquals(listOf("session"), result.promoted.map { it.id })
    }

    @Test
    fun `the same words with no standing support the one stated, and a standing said after none is a change`() {
        val stated = proposition("stated", PropositionStanding.AGREED)
        val unsaid = proposition("unsaid", null)

        val sessionUnsaid = DefaultMemoryConsolidator().consolidate(listOf(unsaid), listOf(stated))
        assertEquals(listOf("stated"), sessionUnsaid.reinforced.map { it.id }, "the only live standing for the words")
        assertEquals(PropositionStanding.AGREED, sessionUnsaid.reinforced.single().standing)
        assertEquals(emptyList<Proposition>(), sessionUnsaid.standingChanges, "no standing said, so no standing changed")
        assertEquals(emptyList<Proposition>(), sessionUnsaid.promoted)

        val sessionStated = DefaultMemoryConsolidator().consolidate(listOf(stated), listOf(unsaid))
        assertEquals(emptyList<Proposition>(), sessionStated.reinforced)
        assertEquals(listOf("stated"), sessionStated.standingChanges.map { it.id })
        assertEquals(listOf("unsaid"), sessionStated.standingChanges.single().contradicts())
    }

    @Test
    fun `the same standing, or none on both sides, reinforces as before`() {
        for (standing in listOf(PropositionStanding.PROPOSED, null)) {
            val stored = proposition("stored", standing)
            val session = proposition("session", standing)

            val result = DefaultMemoryConsolidator().consolidate(listOf(session), listOf(stored))

            assertEquals(listOf("stored"), result.reinforced.map { it.id }, "standing $standing")
            assertEquals(emptyList<Proposition>(), result.standingChanges)
        }
    }

    @Test
    fun `a stored proposition a standing change superseded is not reinforced in the same call`() {
        val stored = proposition("stored", PropositionStanding.PROPOSED, observedAt = Instant.parse("2026-12-01T00:00:00Z"))
        val agreed = proposition("agreed", PropositionStanding.AGREED, observedAt = Instant.parse("2026-12-02T00:00:00Z"))
        val proposedAgain = proposition("again", PropositionStanding.PROPOSED)

        val result = DefaultMemoryConsolidator(standingResolver = StandingChangeResolver.NEWEST)
            .consolidate(listOf(agreed, proposedAgain), listOf(stored))

        assertEquals(emptyList<Proposition>(), result.reinforced)
        assertEquals(PropositionStatus.SUPERSEDED, result.standingChanges.single { it.id == "stored" }.status)
    }

    @Test
    fun `a stored proposition both reinforced and linked is reported once, in reinforced`() {
        val stored = proposition("stored", PropositionStanding.PROPOSED)
        val proposedAgain = proposition("again", PropositionStanding.PROPOSED).copy(grounding = listOf("g-new"))
        val agreed = proposition("agreed", PropositionStanding.AGREED)
        val storedHolds = StandingChangeResolver { _, _ -> StandingResolution.storedHolds("test") }

        val result = DefaultMemoryConsolidator(standingResolver = storedHolds)
            .consolidate(listOf(proposedAgain, agreed), listOf(stored))

        val reinforced = result.reinforced.single()
        assertEquals("stored", reinforced.id)
        assertEquals(listOf("agreed"), reinforced.supersedes())
        assertTrue("g-new" in reinforced.grounding)
        assertEquals(listOf("agreed"), result.standingChanges.map { it.id })
        assertEquals(PropositionStatus.SUPERSEDED, result.standingChanges.single().status)
    }

    @Test
    fun `a merge with a stored proposition a standing change superseded is born active, without its links`() {
        val stored = proposition("stored", PropositionStanding.PROPOSED, confidence = 0.9, observedAt = Instant.parse("2026-12-01T00:00:00Z"))
        // Similar enough to merge with the stored one in its own standing (0.86), not the same words;
        // said before the agreement, so it meets the stored one while that is still live.
        val similar = proposition(
            "similar", PropositionStanding.PROPOSED, text = "Jonas goes with Malerbetrieb Nord GmbH",
            observedAt = Instant.parse("2026-12-01T12:00:00Z"),
        )
        val agreed = proposition("agreed", PropositionStanding.AGREED, observedAt = Instant.parse("2026-12-02T00:00:00Z"))

        val result = DefaultMemoryConsolidator(standingResolver = StandingChangeResolver.NEWEST)
            .consolidate(listOf(similar, agreed), listOf(stored))

        assertEquals(PropositionStatus.SUPERSEDED, result.standingChanges.single { it.id == "stored" }.status)
        val merge = result.merged.single().result
        assertEquals(PropositionStatus.ACTIVE, merge.status, "the merge is a live claim of its own")
        assertEquals(emptyList<String>(), merge.supersedes())
        assertEquals(emptyList<String>(), merge.contradicts())
    }

    @Test
    fun `a session's propositions are taken in the order they were said, whatever the list order`() {
        val stored = proposition("stored", PropositionStanding.PROPOSED, observedAt = Instant.parse("2026-12-01T00:00:00Z"))
        val agreed = proposition("agreed", PropositionStanding.AGREED, observedAt = Instant.parse("2026-12-02T00:00:00Z"))
        val proposedAgain = proposition("again", PropositionStanding.PROPOSED, observedAt = Instant.parse("2026-12-03T00:00:00Z"))
        val consolidator = DefaultMemoryConsolidator(standingResolver = StandingChangeResolver.NEWEST)

        for (batch in listOf(listOf(agreed, proposedAgain), listOf(proposedAgain, agreed))) {
            val result = consolidator.consolidate(batch, listOf(stored))

            val byId = result.standingChanges.associateBy { it.id }
            assertEquals(setOf("stored", "agreed", "again"), byId.keys, "batch ${batch.map { it.id }}")
            assertEquals(emptyList<Proposition>(), result.reinforced, "batch ${batch.map { it.id }}")
            assertEquals(PropositionStatus.ACTIVE, byId.getValue("again").status, "batch ${batch.map { it.id }}")
            assertEquals(listOf("agreed"), byId.getValue("again").supersedes(), "batch ${batch.map { it.id }}")
        }
    }

    @Test
    fun `promoted and discarded come back in the order the propositions were said, not the list order`() {
        val first = proposition("first", PropositionStanding.PROPOSED, text = "Jonas paints the hall", observedAt = Instant.parse("2026-12-01T00:00:00Z"))
        val second = proposition("second", null, text = "Jonas paints the stairs", observedAt = Instant.parse("2026-12-02T00:00:00Z"))
        val lowFirst = proposition("lowFirst", null, text = "Jonas likes blue", confidence = 0.1, observedAt = Instant.parse("2026-12-01T00:00:00Z"))
        val lowSecond = proposition("lowSecond", null, text = "Jonas likes green", confidence = 0.1, observedAt = Instant.parse("2026-12-02T00:00:00Z"))

        val result = DefaultMemoryConsolidator().consolidate(listOf(lowSecond, second, lowFirst, first), emptyList())

        assertEquals(listOf("first", "second"), result.promoted.map { it.id })
        assertEquals(listOf("lowFirst", "lowSecond"), result.discarded.map { it.id })
    }

    @Test
    fun `the session consolidation pass saves both sides of a standing change`() {
        val stored = proposition("stored", PropositionStanding.PROPOSED, observedAt = Instant.parse("2026-12-01T00:00:00Z"))
        val session = proposition("session", PropositionStanding.AGREED, observedAt = Instant.parse("2026-12-02T00:00:00Z"))

        val result = SessionConsolidationPass(DefaultMemoryConsolidator(standingResolver = StandingChangeResolver.NEWEST), listOf(session))
            .run(ContextId("test-context"), listOf(stored))

        val changed = assertInstanceOf(ConsolidationPassResult.Changed::class.java, result)
        assertEquals(setOf("stored", "session"), changed.propositionsToSave.map { it.id }.toSet())
    }
}
