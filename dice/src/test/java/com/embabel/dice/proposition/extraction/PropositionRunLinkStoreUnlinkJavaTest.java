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
package com.embabel.dice.proposition.extraction;

import com.embabel.dice.proposition.Proposition;
import com.embabel.dice.proposition.PropositionStatus;
import com.embabel.dice.proposition.store.InMemoryPropositionRepository;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Collection;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Removes run links from Java.
 */
class PropositionRunLinkStoreUnlinkJavaTest {

    private static final String TENANT = "java-unlink-tenant";

    private static final String NEIGHBOUR = "java-unlink-neighbour";

    private final InMemoryExtractionRunStore runs = new InMemoryExtractionRunStore();

    private final InMemoryPropositionRepository propositions = new InMemoryPropositionRepository(null);

    private final InMemoryPropositionRunLinkStore store;

    private final ExtractionRunKey key = ExtractionRunKey.of(TENANT, "run-1");

    PropositionRunLinkStoreUnlinkJavaTest() {
        runs.save(run(TENANT));
        runs.save(run(NEIGHBOUR));
        propositions.save(proposition("p1", TENANT));
        propositions.save(proposition("p2", TENANT));
        propositions.save(proposition("nb-1", NEIGHBOUR));
        store = new InMemoryPropositionRunLinkStore(runs, propositions);
    }

    /**
     * Builds the running run every test links against.
     *
     * @param contextId the tenant that holds the run
     * @return a run with id {@code run-1}
     */
    private static ExtractionRun run(String contextId) {
        return ExtractionRun.of(
                contextId,
                ExtractionRunLineage.root(new ExtractionRunRef("run-1")),
                ExtractionRunStatus.RUNNING,
                Instant.now());
    }

    /**
     * Builds an active proposition.
     *
     * @param id the proposition id
     * @param contextId the tenant that holds it
     * @return the proposition
     */
    private static Proposition proposition(String id, String contextId) {
        Instant now = Instant.now();
        return Proposition.create(
                id,
                contextId,
                "Alice is a software engineer",
                List.of(),
                0.8,
                0.0,
                0.5,
                null,
                List.of(),
                now,
                now,
                Instant.now(),
                PropositionStatus.ACTIVE
        );
    }

    @Test
    void unlinkRemovesTheLinkAndASecondCallRemovesNothing() {
        store.link(key, List.of("p1", "p2"));

        assertEquals(1, store.unlink(key, List.of("p1")));

        assertTrue(store.runsOf(TENANT, "p1", 10).isEmpty());
        assertEquals(List.of("p2"), store.propositionsOf(key, 10));
        assertEquals(0, store.unlink(key, List.of("p1")));
    }

    @Test
    void aRepeatedIdCountsOnce() {
        store.link(key, List.of("p1"));

        assertEquals(1, store.unlink(key, List.of("p1", "p1")));
    }

    @Test
    void anEmptyBatchRemovesNothing() {
        store.link(key, List.of("p1"));

        assertEquals(0, store.unlink(ExtractionRunKey.of(TENANT, "no-such-run"), List.of()));

        assertEquals(List.of(new ExtractionRunRef("run-1")), store.runsOf(TENANT, "p1", 10));
    }

    @Test
    void aNeighboursPropositionIsRejectedAndNothingIsRemoved() {
        store.link(key, List.of("p1"));

        PropositionRunLinkScopeException rejected = assertThrows(
                PropositionRunLinkScopeException.class,
                () -> store.unlink(key, List.of("p1", "nb-1")));

        assertEquals(List.of("nb-1"), rejected.getPropositionIds());
        assertEquals(List.of("p1"), store.propositionsOf(key, 10));
    }

    @Test
    void aRunTheTenantDoesNotHoldIsRejected() {
        assertThrows(
                ExtractionRunNotFoundException.class,
                () -> store.unlink(ExtractionRunKey.of(TENANT, "no-such-run"), List.of("p1")));
    }

    @Test
    void aStoreWrittenBeforeUnlinkStillCompilesAndRefusesIt() {
        PropositionRunLinkStore legacy = new PropositionRunLinkStore() {
            @Override
            public int link(ExtractionRunKey runKey, Collection<String> propositionIds) {
                return 0;
            }

            @Override
            public List<ExtractionRunRef> runsOf(String contextIdValue, String propositionId, int limit) {
                return List.of();
            }

            @Override
            public List<String> propositionsOf(ExtractionRunKey runKey, int limit) {
                return List.of();
            }
        };

        assertThrows(UnsupportedOperationException.class, () -> legacy.unlink(key, List.of("p1")));
    }
}
