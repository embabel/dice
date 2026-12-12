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
import com.embabel.dice.proposition.EntityMention
import com.embabel.dice.proposition.MentionRole
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.extraction.ExtractionRun
import com.embabel.dice.proposition.extraction.ExtractionRunKey
import com.embabel.dice.proposition.extraction.ExtractionRunLineage
import com.embabel.dice.proposition.extraction.ExtractionRunNotFoundException
import com.embabel.dice.proposition.extraction.ExtractionRunRef
import com.embabel.dice.proposition.extraction.ExtractionRunStatus
import com.embabel.dice.proposition.extraction.PropositionRunLinkScopeException
import com.embabel.dice.proposition.extraction.PropositionRunLinkStore
import org.jetbrains.annotations.ApiStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import java.time.Instant

/**
 * Cross-backend contract for [PropositionRunLinkStore]: the tenant guard on the write, idempotency,
 * the two bounded reads, and removing links, which every store must support. Each subclass supplies a
 * store already holding the fixtures below, so a backend that disagrees with the in-memory reference
 * fails at authoring time.
 *
 * The cases here are the ones a backend gets wrong in a way a single-backend test would miss. A
 * write that upserts without resolving its endpoints accepts a cross-tenant link silently. A read
 * that scopes on the run id and forgets the tenant returns a neighbour's rows. A batch that writes
 * as it validates leaves half a link set behind when one id is rejected.
 */
@ApiStatus.Experimental
abstract class AbstractPropositionRunLinkStoreContractTest {

    protected val tenant: ContextId = ContextId("link-tenant")
    protected val neighbour: ContextId = ContextId("link-neighbour")
    protected val startedAt: Instant = Instant.parse("2026-08-31T10:15:30Z")

    /** Runs the fixture stores under both tenants, by id. */
    protected val fixtureRunIds: List<String> = listOf("link-run-a", "link-run-b")

    /**
     * Propositions the fixture stores in [tenant].
     *
     * The neighbour's are separate ids rather than the same ones, because a proposition id is
     * globally unique — one id is one proposition in one tenant, and the graph carries a uniqueness
     * constraint saying so. Run ids are the opposite: host-minted and tenant-qualified, so both
     * tenants hold [fixtureRunIds], which is the arrangement that catches a query scoping on the run
     * id and forgetting the tenant.
     */
    protected val fixturePropositionIds: List<String> = listOf("prop-1", "prop-2", "prop-3")

    /** Propositions the fixture stores in [neighbour]. */
    protected val neighbourPropositionIds: List<String> = listOf("nb-prop-1", "nb-prop-2")

    /**
     * A proposition in [tenant] that exactly one test deletes.
     *
     * It gets its own id because a backend may not be able to put a deleted proposition back under
     * the same id. One disposable fixture is cheaper than making every backend's seeding re-entrant.
     */
    protected val disposablePropositionId: String = "prop-disposable"

    /**
     * Removes a proposition from whatever store backs this store's proposition end, as a host
     * deleting a claim would.
     *
     * Deletion is not on [PropositionRunLinkStore] — a lineage store does not own propositions — so
     * the suite needs each backend to do it, and then holds both to the same answer about what the
     * reads say afterwards.
     */
    protected abstract fun deleteProposition(id: String)

    /**
     * A store whose backend already holds [fixtureRunIds] under both tenants,
     * [fixturePropositionIds] in [tenant], [neighbourPropositionIds] in [neighbour], and no links.
     */
    protected abstract fun store(): PropositionRunLinkStore

    protected fun run(runId: String, contextId: ContextId): ExtractionRun = ExtractionRun(
        contextId = contextId,
        lineage = ExtractionRunLineage.root(ExtractionRunRef(runId)),
        status = ExtractionRunStatus.RUNNING,
        startedAt = startedAt,
    )

    protected fun proposition(id: String, contextId: ContextId): Proposition = Proposition(
        id = id,
        contextId = contextId,
        text = "$id in ${contextId.value}",
        mentions = listOf(
            EntityMention(span = "Alice", type = "Person", resolvedId = "e-alice", role = MentionRole.SUBJECT),
        ),
        confidence = 0.9,
        grounding = listOf("chunk-1"),
    )

    /** [tenant] as a plain string, for Java subclasses. */
    protected val tenantValue: String get() = tenant.value

    /** [neighbour] as a plain string, for Java subclasses. */
    protected val neighbourValue: String get() = neighbour.value

    /**
     * Builds a fixture run from a plain context id. Java subclasses seed with this.
     *
     * @param runId The run id, one of [fixtureRunIds].
     * @param contextIdValue The context the run belongs to.
     * @return The run to save.
     */
    protected fun runIn(runId: String, contextIdValue: String): ExtractionRun = run(runId, ContextId(contextIdValue))

    /**
     * Builds a fixture proposition from a plain context id. Java subclasses seed with this.
     *
     * @param id The proposition id.
     * @param contextIdValue The context the proposition belongs to.
     * @return The proposition to save.
     */
    protected fun propositionIn(id: String, contextIdValue: String): Proposition =
        proposition(id, ContextId(contextIdValue))

    private fun key(runId: String, contextId: ContextId = tenant) =
        ExtractionRunKey(contextId, ExtractionRunRef(runId))

    // ---- the write ----

    @Test
    @DisplayName("a link is readable from both ends")
    open fun aLinkIsReadableFromBothEnds() {
        val store = store()

        assertEquals(2, store.link(key("link-run-a"), listOf("prop-1", "prop-2")))

        assertEquals(listOf("prop-1", "prop-2"), store.propositionsOf(key("link-run-a"), 10))
        assertEquals(
            listOf(ExtractionRunRef("link-run-a")),
            store.runsOf(tenant, "prop-1", 10),
        )
    }

    @Test
    @DisplayName("linking is idempotent and counts the same on a replay")
    open fun linkingIsIdempotentAndCountsTheSameOnAReplay() {
        val store = store()

        val first = store.link(key("link-run-a"), listOf("prop-1", "prop-2"))
        val second = store.link(key("link-run-a"), listOf("prop-1", "prop-2"))

        assertEquals(first, second)
        assertEquals(listOf("prop-1", "prop-2"), store.propositionsOf(key("link-run-a"), 10))
    }

    @Test
    @DisplayName("a repeated id in one call is one link")
    open fun aRepeatedIdInOneCallIsOneLink() {
        val store = store()

        assertEquals(1, store.link(key("link-run-a"), listOf("prop-1", "prop-1", "prop-1")))
        assertEquals(listOf("prop-1"), store.propositionsOf(key("link-run-a"), 10))
    }

    @Test
    @DisplayName("one proposition links to many runs and one run links to many propositions")
    open fun onePropositionLinksToManyRunsAndOneRunLinksToManyPropositions() {
        // The many-to-many claim, which is what makes re-extraction expressible at all.
        val store = store()

        store.link(key("link-run-a"), listOf("prop-1", "prop-2"))
        store.link(key("link-run-b"), listOf("prop-1", "prop-3"))

        assertEquals(
            listOf(ExtractionRunRef("link-run-a"), ExtractionRunRef("link-run-b")),
            store.runsOf(tenant, "prop-1", 10),
        )
        assertEquals(listOf("prop-1", "prop-2"), store.propositionsOf(key("link-run-a"), 10))
        assertEquals(listOf("prop-1", "prop-3"), store.propositionsOf(key("link-run-b"), 10))
    }

    @Test
    @DisplayName("an empty batch is a no-op")
    open fun anEmptyBatchIsANoOp() {
        val store = store()

        assertEquals(0, store.link(key("link-run-a"), emptyList()))
        assertTrue(store.propositionsOf(key("link-run-a"), 10).isEmpty())
    }

    @Test
    @DisplayName("the single-proposition convenience writes the same link")
    open fun theSinglePropositionConvenienceWritesTheSameLink() {
        val store = store()

        assertEquals(1, store.link(key("link-run-a"), "prop-2"))
        assertEquals(listOf("prop-2"), store.propositionsOf(key("link-run-a"), 10))
    }

    // ---- the tenant guard ----

    @Test
    @DisplayName("a link against a run this tenant does not hold is rejected")
    open fun aLinkAgainstARunThisTenantDoesNotHoldIsRejected() {
        val store = store()

        assertThrows(ExtractionRunNotFoundException::class.java) {
            store.link(key("link-run-absent"), listOf("prop-1"))
        }
        assertTrue(store.runsOf(tenant, "prop-1", 10).isEmpty())
    }

    @Test
    @DisplayName("a run cannot claim a neighbour's proposition")
    open fun aRunCannotClaimANeighboursProposition() {
        // `nb-prop-1` exists and belongs to another tenant. A backend that upserts without
        // resolving its endpoints gets this case wrong. It differs from an id nobody holds.
        val store = store()

        val rejected = assertThrows(PropositionRunLinkScopeException::class.java) {
            store.link(key("link-run-a"), listOf("nb-prop-1"))
        }

        assertEquals(listOf("nb-prop-1"), rejected.propositionIds)
        assertTrue(store.propositionsOf(key("link-run-a"), 10).isEmpty())
        assertTrue(store.runsOf(tenant, "nb-prop-1", 10).isEmpty())
    }

    @Test
    @DisplayName("a link naming a proposition nobody holds is rejected and writes nothing")
    open fun aLinkNamingAPropositionNobodyHoldsIsRejectedAndWritesNothing() {
        val store = store()

        val rejected = assertThrows(PropositionRunLinkScopeException::class.java) {
            store.link(key("link-run-a"), listOf("prop-1", "prop-nowhere"))
        }

        assertEquals(listOf("prop-nowhere"), rejected.propositionIds)
        // Nothing partial: the good id in the same batch was not written either.
        assertTrue(store.propositionsOf(key("link-run-a"), 10).isEmpty())
    }

    // ---- bounded, scoped reads ----

    @Test
    @DisplayName("both reads are bounded and ordered by id")
    open fun bothReadsAreBoundedAndOrderedById() {
        val store = store()
        store.link(key("link-run-a"), listOf("prop-3", "prop-1", "prop-2"))
        store.link(key("link-run-b"), listOf("prop-1"))

        assertEquals(listOf("prop-1", "prop-2"), store.propositionsOf(key("link-run-a"), 2))
        assertEquals(
            listOf(ExtractionRunRef("link-run-a")),
            store.runsOf(tenant, "prop-1", 1),
        )
    }

    @Test
    @DisplayName("both reads reject a limit that is not positive")
    open fun bothReadsRejectALimitThatIsNotPositive() {
        val store = store()

        listOf(0, -1).forEach { limit ->
            assertThrows(IllegalArgumentException::class.java) {
                store.propositionsOf(key("link-run-a"), limit)
            }
            assertThrows(IllegalArgumentException::class.java) {
                store.runsOf(tenant, "prop-1", limit)
            }
        }
    }

    @Test
    @DisplayName("every read fails closed across tenants")
    open fun everyReadFailsClosedAcrossTenants() {
        // Both tenants hold a run called `link-run-a`. Only the neighbour's has links, and nothing
        // this tenant asks returns them.
        val store = store()
        store.link(key("link-run-a", neighbour), listOf("nb-prop-1", "nb-prop-2"))

        assertTrue(store.propositionsOf(key("link-run-a", tenant), 10).isEmpty())
        assertTrue(store.runsOf(tenant, "nb-prop-1", 10).isEmpty())
        assertEquals(
            listOf("nb-prop-1", "nb-prop-2"),
            store.propositionsOf(key("link-run-a", neighbour), 10),
        )
        assertEquals(
            listOf(ExtractionRunRef("link-run-a")),
            store.runsOf(neighbour, "nb-prop-1", 10),
        )
    }

    @Test
    @DisplayName("link reports exactly the ids it was given")
    open fun linkReportsExactlyTheIdsItWasGiven() {
        // The number is the batch's own size, on the first write and on a replay. A backend that
        // returned "how many were new" would report 2 then 0 and invite a caller to read 0 as
        // failure; one that linked a subset and returned that subset's size would be reporting a
        // partial write as a success.
        val store = store()

        assertEquals(2, store.link(key("link-run-a"), listOf("prop-1", "prop-2")))
        assertEquals(2, store.link(key("link-run-a"), listOf("prop-1", "prop-2")))
        assertEquals(3, store.link(key("link-run-a"), listOf("prop-1", "prop-2", "prop-3")))
    }

    @Test
    @DisplayName("a link to a deleted proposition disappears from both reads")
    open fun aLinkToADeletedPropositionDisappearsFromBothReads() {
        // A link is about a claim that exists. Delete the claim and the lineage goes with it: on a
        // graph because the edge is detached with the node, and a reference implementation has to
        // agree rather than keep answering from a map the deletion never reached. Otherwise
        // `runsOf` outlives its subject and the audit reports lineage for something the store no
        // longer holds.
        val store = store()
        store.link(key("link-run-a"), listOf(disposablePropositionId, "prop-1"))

        assertEquals(
            listOf(ExtractionRunRef("link-run-a")),
            store.runsOf(tenant, disposablePropositionId, 10),
        )
        assertTrue(disposablePropositionId in store.propositionsOf(key("link-run-a"), 10))

        deleteProposition(disposablePropositionId)

        assertTrue(
            store.runsOf(tenant, disposablePropositionId, 10).isEmpty(),
            "a deleted proposition has no runs",
        )
        assertEquals(
            listOf("prop-1"),
            store.propositionsOf(key("link-run-a"), 10),
            "the run keeps the claims that still exist and loses the one that does not",
        )
    }

    @Test
    @DisplayName("a read for an unknown proposition or run is empty rather than an error")
    open fun aReadForAnUnknownPropositionOrRunIsEmptyRatherThanAnError() {
        val store = store()

        assertTrue(store.runsOf(tenant, "prop-nowhere", 10).isEmpty())
        assertTrue(store.propositionsOf(key("link-run-absent"), 10).isEmpty())
    }

    // ---- removing links ----

    @Test
    @DisplayName("unlink removes exactly the named links")
    open fun unlinkRemovesExactlyTheNamedLinks() {
        val store = store()
        store.link(key("link-run-a"), listOf("prop-1", "prop-2", "prop-3"))
        store.link(key("link-run-b"), listOf("prop-1"))

        assertEquals(2, store.unlink(key("link-run-a"), listOf("prop-1", "prop-2")))

        assertEquals(listOf("prop-3"), store.propositionsOf(key("link-run-a"), 10))
        assertEquals(
            listOf(ExtractionRunRef("link-run-b")),
            store.runsOf(tenant, "prop-1", 10),
        )
        assertTrue(store.runsOf(tenant, "prop-2", 10).isEmpty())
        assertEquals(listOf("prop-1"), store.propositionsOf(key("link-run-b"), 10))
    }

    @Test
    @DisplayName("a second unlink removes nothing and answers 0")
    open fun aSecondUnlinkRemovesNothing() {
        // prop-2 keeps the run's links non-empty, so the second call reaches the count.
        val store = store()
        store.link(key("link-run-a"), listOf("prop-1", "prop-2"))

        assertEquals(1, store.unlink(key("link-run-a"), listOf("prop-1")))
        assertEquals(0, store.unlink(key("link-run-a"), listOf("prop-1")))
        assertEquals(listOf("prop-2"), store.propositionsOf(key("link-run-a"), 10))
    }

    @Test
    @DisplayName("unlinking a proposition the run is not linked to answers 0")
    open fun unlinkingAPropositionTheRunIsNotLinkedToAnswersZero() {
        val store = store()
        store.link(key("link-run-a"), listOf("prop-1"))

        assertEquals(0, store.unlink(key("link-run-a"), listOf("prop-2")))
        assertEquals(listOf("prop-1"), store.propositionsOf(key("link-run-a"), 10))
    }

    @Test
    @DisplayName("a repeated id in one unlink counts once")
    open fun aRepeatedIdInOneUnlinkCountsOnce() {
        val store = store()
        store.link(key("link-run-a"), listOf("prop-1", "prop-2"))

        assertEquals(1, store.unlink(key("link-run-a"), listOf("prop-1", "prop-1")))
        assertEquals(listOf("prop-2"), store.propositionsOf(key("link-run-a"), 10))
    }

    @Test
    @DisplayName("an empty unlink is a no-op")
    open fun anEmptyUnlinkIsANoOp() {
        val store = store()
        store.link(key("link-run-a"), listOf("prop-1"))

        assertEquals(0, store.unlink(key("link-run-a"), emptyList()))
        // An empty batch runs no check, so an unknown run is not an error here.
        assertEquals(0, store.unlink(key("link-run-absent"), emptyList()))
        assertEquals(listOf("prop-1"), store.propositionsOf(key("link-run-a"), 10))
    }

    @Test
    @DisplayName("an unlink against a run this tenant does not hold is rejected")
    open fun anUnlinkAgainstARunThisTenantDoesNotHoldIsRejected() {
        val store = store()

        assertThrows(ExtractionRunNotFoundException::class.java) {
            store.unlink(key("link-run-absent"), listOf("prop-1"))
        }
    }

    @Test
    @DisplayName("an unlink naming a neighbour's proposition is rejected and removes nothing")
    open fun anUnlinkNamingANeighboursPropositionIsRejectedAndRemovesNothing() {
        // The neighbour's own link under the same run id must survive the rejection.
        val store = store()
        store.link(key("link-run-a"), listOf("prop-1"))
        store.link(key("link-run-a", neighbour), listOf("nb-prop-1"))

        val rejected = assertThrows(PropositionRunLinkScopeException::class.java) {
            store.unlink(key("link-run-a"), listOf("prop-1", "nb-prop-1"))
        }

        assertEquals(listOf("nb-prop-1"), rejected.propositionIds)
        assertEquals(listOf("prop-1"), store.propositionsOf(key("link-run-a"), 10))
        assertEquals(listOf("nb-prop-1"), store.propositionsOf(key("link-run-a", neighbour), 10))
    }

    @Test
    @DisplayName("an unlink naming a proposition nobody holds is rejected and removes nothing")
    open fun anUnlinkNamingAPropositionNobodyHoldsIsRejectedAndRemovesNothing() {
        val store = store()
        store.link(key("link-run-a"), listOf("prop-1", "prop-2"))

        val rejected = assertThrows(PropositionRunLinkScopeException::class.java) {
            store.unlink(key("link-run-a"), listOf("prop-1", "prop-nowhere"))
        }

        assertEquals(listOf("prop-nowhere"), rejected.propositionIds)
        assertEquals(listOf("prop-1", "prop-2"), store.propositionsOf(key("link-run-a"), 10))
    }

    @Test
    @DisplayName("an unlinked pair can be linked again")
    open fun anUnlinkedPairCanBeLinkedAgain() {
        val store = store()
        store.link(key("link-run-a"), listOf("prop-1"))
        assertEquals(1, store.unlink(key("link-run-a"), listOf("prop-1")))
        assertTrue(store.propositionsOf(key("link-run-a"), 10).isEmpty())
        assertTrue(store.runsOf(tenant, "prop-1", 10).isEmpty())

        assertEquals(1, store.link(key("link-run-a"), listOf("prop-1")))

        assertEquals(listOf("prop-1"), store.propositionsOf(key("link-run-a"), 10))
        assertEquals(
            listOf(ExtractionRunRef("link-run-a")),
            store.runsOf(tenant, "prop-1", 10),
        )
    }

    @Test
    @DisplayName("an unlink leaves the neighbour's links under the same run id alone")
    open fun anUnlinkLeavesTheNeighboursLinksUnderTheSameRunIdAlone() {
        val store = store()
        store.link(key("link-run-a"), listOf("prop-1", "prop-2"))
        store.link(key("link-run-a", neighbour), listOf("nb-prop-1", "nb-prop-2"))

        assertEquals(1, store.unlink(key("link-run-a"), listOf("prop-1")))

        assertEquals(listOf("prop-2"), store.propositionsOf(key("link-run-a"), 10))
        assertEquals(listOf("nb-prop-1", "nb-prop-2"), store.propositionsOf(key("link-run-a", neighbour), 10))
        assertEquals(listOf(ExtractionRunRef("link-run-a")), store.runsOf(neighbour, "nb-prop-1", 10))
    }

    @Test
    @DisplayName("a batch mixing a linked and an unlinked proposition counts only the link it removed")
    open fun aMixedBatchCountsOnlyTheLinkItRemoved() {
        val store = store()
        store.link(key("link-run-a"), listOf("prop-1", "prop-3"))

        assertEquals(1, store.unlink(key("link-run-a"), listOf("prop-1", "prop-2")))

        assertEquals(listOf("prop-3"), store.propositionsOf(key("link-run-a"), 10))
        assertTrue(store.runsOf(tenant, "prop-1", 10).isEmpty())
        assertTrue(store.runsOf(tenant, "prop-2", 10).isEmpty())
    }
}
