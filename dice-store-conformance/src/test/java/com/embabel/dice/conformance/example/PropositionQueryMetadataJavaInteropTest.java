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
package com.embabel.dice.conformance.example;

import com.embabel.dice.proposition.Proposition;
import com.embabel.dice.proposition.PropositionQuery;
import com.embabel.dice.proposition.PropositionStatus;
import com.embabel.dice.proposition.store.InMemoryPropositionRepository;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Builds proposition queries with the metadata filter from Java and runs one against a store. */
class PropositionQueryMetadataJavaInteropTest {

    @Test
    void anExistingQueryChainTakesTheMetadataFilter() {
        PropositionQuery base = PropositionQuery.againstContext("java-ctx")
                .withStatus(PropositionStatus.ACTIVE)
                .withMinConfidence(0.5)
                .withLimit(10);

        PropositionQuery filtered = base.withMetadata("repo", "a").withMetadata("station", "review");

        assertEquals(Map.of("repo", "a", "station", "review"), filtered.getMetadataEquals());
        assertNull(base.getMetadataEquals());
    }

    @Test
    void aStoreAnswersTheMetadataFilterFromJava() {
        InMemoryPropositionRepository store = new InMemoryPropositionRepository();
        Proposition repoA = store.save(proposition("java-repo-a", "note in repo a", Map.of("repo", "a")));
        store.save(proposition("java-repo-b", "note in repo b", Map.of("repo", "b")));

        List<String> ids = store.query(PropositionQuery.againstContext("java-ctx").withMetadataEquals(Map.of("repo", "a")))
                .stream()
                .map(Proposition::getId)
                .collect(Collectors.toList());

        assertEquals(List.of(repoA.getId()), ids);
    }

    @Test
    void aNullMetadataValueIsRefused() {
        Map<String, String> metadata = new HashMap<>();
        metadata.put("repo", null);
        PropositionQuery query = PropositionQuery.againstContext("java-ctx");

        assertThrows(IllegalArgumentException.class, () -> query.withMetadataEquals(metadata));
    }

    private static Proposition proposition(String id, String text, Map<String, Object> metadata) {
        Instant now = Instant.now();
        return Proposition.create(id, "java-ctx", text, List.of(), 0.9, 0.0, 0.5, null, List.of(),
                now, now, now, PropositionStatus.ACTIVE, 0, List.of(), 0, metadata);
    }
}
