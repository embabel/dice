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
package com.embabel.dice.conformance

import com.embabel.agent.core.ContextId
import com.embabel.dice.common.DiceMetadataKeys
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.PropositionQuery
import com.embabel.dice.proposition.PropositionQuery.OrderBy
import com.embabel.dice.proposition.PropositionStanding
import com.embabel.dice.proposition.PropositionStatus
import com.embabel.dice.proposition.PropositionStore
import com.embabel.dice.temporal.TemporalMetadata
import org.jetbrains.annotations.ApiStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Instant

/**
 * Cross-backend contract for [PropositionStore.query]: the same [PropositionQuery] must return the
 * same results whichever backend is injected. Each subclass supplies a store and inherits the whole
 * suite, so a divergence between the in-memory and graph implementations fails at authoring time
 * instead of in production.
 *
 * The focus is the two filters whose semantics are easy to drift per backend:
 * - the trust gate ([PropositionQuery.minTrustScore]), which is fail-open — an unscored proposition
 *   passes — and
 * - the "revised" clock, which keys on last-touched (the later of content/metadata revision), not the
 *   decay anchor, so a metadata-only touch counts as a revision.
 */
@ApiStatus.Experimental
abstract class AbstractPropositionStoreContractTest {

    /** A fresh, empty store for the test about to run. */
    protected abstract fun store(): PropositionStore

    private val ctx = ContextId("contract-ctx")

    private fun prop(
        text: String,
        trustScore: Double? = null,
        contentRevised: Instant = Instant.now(),
        metadataRevised: Instant = contentRevised,
    ): Proposition = Proposition(
        contextId = ctx,
        text = text,
        mentions = emptyList(),
        confidence = 0.9,
        contentRevised = contentRevised,
        metadataRevised = metadataRevised,
        metadata = trustScore?.let { mapOf(DiceMetadataKeys.TRUST_SCORE to it) } ?: emptyMap(),
    )

    // ---- standing: kept as saved, and absent reads as null ----

    @Test
    @DisplayName("standing round-trips, and a proposition saved without one reads back without one")
    open fun standingRoundTripsAndAbsentReadsAsNull() {
        val store = store()
        val proposed = store.save(prop("Jonas proposes Malerbetrieb Nord").copy(standing = PropositionStanding.PROPOSED))
        val unsaid = store.save(prop("Lea lives in Hamburg"))

        assertEquals(PropositionStanding.PROPOSED, store.findById(proposed.id)?.standing)
        assertEquals(null, store.findById(unsaid.id)?.standing)
        val agreed = store.save(store.findById(proposed.id)!!.withStanding(PropositionStanding.AGREED))
        assertEquals(PropositionStanding.AGREED, store.findById(agreed.id)?.standing)
        assertEquals(
            mapOf(proposed.id to PropositionStanding.AGREED, unsaid.id to null),
            store.query(PropositionQuery.forContextId(ctx)).associate { it.id to it.standing },
        )
    }

    @Test
    @DisplayName("a standing change in the same words is its own proposition, and its links and what resolved it round-trip")
    open fun standingChangeLinksAndResolutionRoundTrip() {
        val store = store()
        // The same words in each standing: a standing change is a proposition of its own, never
        // folded into the one stored, so a store that dedups exact text keys on the standing too.
        val words = "Jonas and Malerbetrieb Nord on the painting job"
        val proposed = store.save(
            prop(words).copy(standing = PropositionStanding.PROPOSED, status = PropositionStatus.SUPERSEDED),
        )
        val agreed = store.save(
            prop(words).copy(
                standing = PropositionStanding.AGREED,
                temporal = TemporalMetadata(supersedes = listOf(proposed.id)),
                metadata = mapOf(DiceMetadataKeys.RESOLVED_BY to "newest: incoming is not older than stored"),
            ),
        )
        val declined = store.save(
            prop(words).copy(
                standing = PropositionStanding.DECLINED,
                temporal = TemporalMetadata(contradicts = listOf(agreed.id)),
            ),
        )

        assertEquals(3, setOf(proposed.id, agreed.id, declined.id).size)
        assertEquals(PropositionStatus.SUPERSEDED, store.findById(proposed.id)?.status)
        assertEquals(PropositionStanding.PROPOSED, store.findById(proposed.id)?.standing)
        val readAgreed = store.findById(agreed.id)!!
        assertEquals(PropositionStatus.ACTIVE, readAgreed.status)
        assertEquals(PropositionStanding.AGREED, readAgreed.standing)
        assertEquals(listOf(proposed.id), readAgreed.temporal?.supersedes)
        assertEquals("newest: incoming is not older than stored", readAgreed.metadata[DiceMetadataKeys.RESOLVED_BY])
        assertEquals(PropositionStanding.DECLINED, store.findById(declined.id)?.standing)
        assertEquals(listOf(agreed.id), store.findById(declined.id)?.temporal?.contradicts)
        assertEquals(
            mapOf(
                proposed.id to PropositionStanding.PROPOSED,
                agreed.id to PropositionStanding.AGREED,
                declined.id to PropositionStanding.DECLINED,
            ),
            store.query(PropositionQuery.forContextId(ctx)).associate { it.id to it.standing },
        )
    }

    @Test
    @DisplayName("the same words with no standing and with a standing are two propositions")
    open fun sameWordsWithAndWithoutAStandingAreTwoPropositions() {
        val store = store()
        val unsaid = store.save(prop("Ana and the Tuesday slot"))
        val asked = store.save(prop("Ana and the Tuesday slot").copy(standing = PropositionStanding.ASKED))

        assertTrue(unsaid.id != asked.id, "a standing makes the same words a proposition of their own")
        assertEquals(null, store.findById(unsaid.id)?.standing)
        assertEquals(PropositionStanding.ASKED, store.findById(asked.id)?.standing)
        assertEquals(2, store.query(PropositionQuery.forContextId(ctx)).size)
    }

    // ---- minTrustScore: honoured identically, and fail-open for unscored propositions ----

    @Test
    @DisplayName("minTrustScore excludes low-trust but keeps high-trust and unscored")
    open fun minTrustScoreExcludesLowTrustButKeepsHighTrustAndUnscored() {
        val store = store()
        val low = store.save(prop("low trust", trustScore = 0.2))
        val high = store.save(prop("high trust", trustScore = 0.8))
        val unscored = store.save(prop("unscored"))

        val result = store.query(PropositionQuery.forContextId(ctx).withMinTrustScore(0.5))

        // high passes the gate; unscored passes (fail-open); low is dropped.
        assertEquals(setOf(high.id, unscored.id), result.map { it.id }.toSet())
        assertEquals(false, result.any { it.id == low.id })
    }

    // ---- "revised" semantics key on lastTouched (a metadata-only touch counts as a revision) ----

    private val old = Instant.parse("2020-01-01T00:00:00Z")
    private val mid = Instant.parse("2021-01-01T00:00:00Z")
    private val recent = Instant.parse("2023-01-01T00:00:00Z")
    private val cutoff = Instant.parse("2022-01-01T00:00:00Z")

    @Test
    @DisplayName("revisedAfter filters on lastTouched, so a recent metadata touch keeps an old-content proposition")
    open fun revisedAfterFiltersOnLastTouchedSoARecentMetadataTouchKeepsAnOldContentProposition() {
        val store = store()
        // Content last changed in 2020 but metadata was touched in 2023 → lastTouched = 2023.
        val touched = store.save(prop("old content, recent metadata", contentRevised = old, metadataRevised = recent))
        // Both clocks in 2021 → lastTouched = 2021.
        val stale = store.save(prop("untouched since 2021", contentRevised = mid, metadataRevised = mid))

        val result = store.query(PropositionQuery.forContextId(ctx).withRevisedAfter(cutoff))

        // Keyed on contentRevised, `touched` (2020) would be wrongly excluded; on lastTouched it stays.
        assertEquals(setOf(touched.id), result.map { it.id }.toSet())
        assertEquals(false, result.any { it.id == stale.id })
    }

    @Test
    @DisplayName("REVISED_DESC orders by lastTouched")
    open fun revisedDescOrdersByLastTouched() {
        val store = store()
        val touched = store.save(prop("old content, recent metadata", contentRevised = old, metadataRevised = recent))
        val stale = store.save(prop("untouched since 2021", contentRevised = mid, metadataRevised = mid))

        val result = store.query(PropositionQuery.forContextId(ctx).withOrderBy(OrderBy.REVISED_DESC))

        // lastTouched: touched (2023) before stale (2021). Keyed on contentRevised this would reverse.
        assertEquals(listOf(touched.id, stale.id), result.map { it.id })
    }

    // ---- count(query): a filtered count agrees with the size of the same query's results ----

    @Test
    @DisplayName("count(query) equals the number of matching propositions")
    open fun countQueryEqualsTheNumberOfMatchingPropositions() {
        val store = store()
        store.save(propWithConfidence("high a", 0.9))
        store.save(propWithConfidence("high b", 0.8))
        store.save(propWithConfidence("low", 0.2))

        val query = PropositionQuery.forContextId(ctx).withMinEffectiveConfidence(0.5)
        // The pushed-down count must equal what a full materialise-and-size would return.
        assertEquals(store.query(query).size, store.count(query))
        assertEquals(2, store.count(query))
    }

    @Test
    @DisplayName("count(query) is capped by the query's limit")
    open fun countQueryIsCappedByTheQuerysLimit() {
        val store = store()
        store.save(propWithConfidence("high a", 0.9))
        store.save(propWithConfidence("high b", 0.8))
        store.save(propWithConfidence("high c", 0.7))

        // Three matches, but the query caps at two — count must mirror query().size, which truncates
        // to the limit. A server-side count that ignored the cap would return 3.
        val query = PropositionQuery.forContextId(ctx).withMinEffectiveConfidence(0.5).withLimit(2)
        assertEquals(store.query(query).size, store.count(query))
        assertEquals(2, store.count(query))
    }

    // ---- pinned: true keeps only pinned, false keeps only unpinned ----

    @Test
    @DisplayName("pinned keeps only pinned or only unpinned propositions")
    open fun pinnedKeepsOnlyPinnedOrOnlyUnpinnedPropositions() {
        val store = store()
        val pinned = store.save(prop("pinned fact").withPinned(true))
        val unpinned = store.save(prop("unpinned fact"))
        val base = PropositionQuery.forContextId(ctx)

        assertEquals(setOf(pinned.id), store.query(base.withPinned(true)).map { it.id }.toSet())
        assertEquals(setOf(unpinned.id), store.query(base.withPinned(false)).map { it.id }.toSet())
        assertEquals(1, store.count(base.withPinned(true)))
        assertEquals(1, store.count(base.withPinned(false)))
    }

    // ---- belowEffectiveConfidence: strict upper bound, mirroring minEffectiveConfidence ----

    @Test
    @DisplayName("belowEffectiveConfidence keeps only propositions strictly under the threshold")
    open fun belowEffectiveConfidenceKeepsOnlyPropositionsStrictlyUnderTheThreshold() {
        val store = store()
        val low = store.save(propWithConfidence("low", 0.2))
        val high = store.save(propWithConfidence("high", 0.9))

        // Fresh saves (age 0) don't decay, so effective confidence == confidence on both backends.
        val result = store.query(PropositionQuery.forContextId(ctx).withBelowEffectiveConfidence(0.5))

        assertEquals(setOf(low.id), result.map { it.id }.toSet())
        assertEquals(false, result.any { it.id == high.id })
    }

    // ---- keywordOverlap: case-insensitive term overlap, ranked by overlap count ----

    @Test
    @DisplayName("keywordOverlap matches case-insensitively and ranks by overlap")
    open fun keywordOverlapMatchesCaseInsensitivelyAndRanksByOverlap() {
        val store = store()
        val canva = store.save(propWithConfidence("I love Canva design", 0.9))
        val both = store.save(propWithConfidence("Canva and Figma both", 0.9))
        store.save(propWithConfidence("something unrelated", 0.9))

        val base = PropositionQuery.forContextId(ctx)
        // Tokens are lower-case; the propositions capitalise "Canva"/"Figma" — matching must ignore case.
        val result = store.keywordOverlap(base, listOf("canva", "figma"), limit = 10)

        assertEquals(setOf(canva.id, both.id), result.map { it.id }.toSet())
        // `both` contains two of the tokens, so it must rank ahead of the single-token hit.
        assertEquals(both.id, result.first().id)
    }

    @Test
    @DisplayName("keywordOverlap returns nothing for empty tokens")
    open fun keywordOverlapReturnsNothingForEmptyTokens() {
        val store = store()
        store.save(propWithConfidence("anything", 0.9))
        assertEquals(emptyList<String>(), store.keywordOverlap(PropositionQuery.forContextId(ctx), emptyList(), 10).map { it.id })
    }

    // ---- metadataEquals: exact String match on every given key ----

    @Test
    @DisplayName("metadataEquals keeps only propositions whose metadata holds the value")
    open fun metadataEqualsKeepsOnlyPropositionsWhoseMetadataHoldsTheValue() {
        val store = store()
        val one = store.save(propWithMetadata("note one in repo a", mapOf("repo" to "a")))
        val two = store.save(propWithMetadata("note two in repo a", mapOf("repo" to "a", "station" to "review")))
        store.save(propWithMetadata("note in repo b", mapOf("repo" to "b")))
        store.save(propWithMetadata("note with no repo", emptyMap()))
        store.save(propWithMetadata("note in repo upper A", mapOf("repo" to "A")))
        store.save(propWithMetadata("note in repo a elsewhere", mapOf("repo" to "a"), ContextId("contract-other-ctx")))

        val q = PropositionQuery.forContextId(ctx).withMetadata("repo", "a")

        assertEquals(setOf(one.id, two.id), store.query(q).map { it.id }.toSet())
        assertEquals(2, store.count(q))
        // A confidence floor with an as-of instant sends stores that decay confidence at read time
        // down a different query path, which must apply the metadata filter too.
        val decayed = q.withMinEffectiveConfidence(0.0).withEffectiveConfidenceAsOf(Instant.parse("2030-01-01T00:00:00Z"))
        assertEquals(setOf(one.id, two.id), store.query(decayed).map { it.id }.toSet())
    }

    @Test
    @DisplayName("metadataEquals with two keys requires both to match")
    open fun metadataEqualsWithTwoKeysRequiresBothToMatch() {
        val store = store()
        store.save(propWithMetadata("repo a only", mapOf("repo" to "a")))
        val both = store.save(propWithMetadata("repo a in review", mapOf("repo" to "a", "station" to "review")))
        store.save(propWithMetadata("repo b in review", mapOf("repo" to "b", "station" to "review")))

        val result = store.query(
            PropositionQuery.forContextId(ctx).withMetadata("repo", "a").withMetadata("station", "review"),
        )

        assertEquals(setOf(both.id), result.map { it.id }.toSet())
    }

    @Test
    @DisplayName("metadataEquals compares keys and String values exactly")
    open fun metadataEqualsComparesKeysAndStringValuesExactly() {
        val store = store()
        val dotted = store.save(propWithMetadata("dotted and ranked", mapOf("scope.repo" to "a", "rank" to 7)))
        store.save(propWithMetadata("plain repo a", mapOf("repo" to "a")))
        val base = PropositionQuery.forContextId(ctx)

        // A dotted key names one flat key in the metadata map.
        assertEquals(setOf(dotted.id), store.query(base.withMetadata("scope.repo", "a")).map { it.id }.toSet())
        // The stored rank is the number 7, and only a String value can equal the filter's "7".
        assertEquals(emptySet<String>(), store.query(base.withMetadata("rank", "7")).map { it.id }.toSet())
        // Keys that look like query syntax match nothing, and a store that builds a query from them must not break.
        val hostileKeys = listOf("repo` = 'a' OR true OR `repo", "repo\") = 'a' OR 1=1 --")
        hostileKeys.forEach { hostileKey ->
            assertEquals(emptySet<String>(), store.query(base.withMetadata(hostileKey, "a")).map { it.id }.toSet())
        }
    }

    @Test
    @DisplayName("keywordOverlap honours metadataEquals")
    open fun keywordOverlapHonoursMetadataEquals() {
        val store = store()
        val repoA = store.save(propWithMetadata("deploy notes for repo a", mapOf("repo" to "a")))
        store.save(propWithMetadata("deploy notes for repo b", mapOf("repo" to "b")))

        val result = store.keywordOverlap(PropositionQuery.forContextId(ctx).withMetadata("repo", "a"), listOf("deploy"), 10)

        assertEquals(setOf(repoA.id), result.map { it.id }.toSet())
    }

    @Test
    @DisplayName("metadataEquals never reads an escape sequence in a key as another key")
    open fun metadataEqualsNeverReadsAnEscapeSequenceInAKeyAsAnotherKey() {
        val store = store()
        store.save(propWithMetadata("key with a backtick", mapOf("a`b" to "x")))
        store.save(propWithMetadata("key with a capital", mapOf("aAb" to "x")))
        val base = PropositionQuery.forContextId(ctx)
        // Each key spells a stored key's middle character as a six-character escape. A store matches
        // nothing for it or refuses it; it never answers with the other key's proposition.
        listOf("a\\u0060b", "a\\u0041b").forEach { escapedKey ->
            val outcome = runCatching { store.query(base.withMetadata(escapedKey, "x")) }
            outcome.onSuccess { assertEquals(emptyList<Proposition>(), it, "key $escapedKey") }
            outcome.onFailure { assertTrue(it is IllegalArgumentException, "key $escapedKey threw $it") }
        }
    }

    private fun propWithMetadata(text: String, metadata: Map<String, Any>, context: ContextId = ctx): Proposition =
        Proposition(contextId = context, text = text, mentions = emptyList(), confidence = 0.9, metadata = metadata)

    private fun propWithConfidence(text: String, confidence: Double): Proposition =
        Proposition(contextId = ctx, text = text, mentions = emptyList(), confidence = confidence)
}
