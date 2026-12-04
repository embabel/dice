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
package com.embabel.dice;

import com.embabel.dice.proposition.Proposition;
import com.embabel.dice.proposition.PropositionStatus;
import com.embabel.dice.proposition.store.JsonFilePropositionRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.module.kotlin.KotlinModule;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Shows a Java host on Jackson 3, the way a Spring Boot 4 app is set up, writing a
 * {@link Proposition} with its own mapper and reading it back, and the JSON file store
 * keeping a proposition across a reopen when driven from Java.
 */
class PropositionJackson3JavaTest {

    /** The mapper a Spring Boot 4 host would build for itself: Jackson 3 with the Kotlin module. */
    private static JsonMapper hostMapper() {
        return JsonMapper.builder()
                .addModule(new KotlinModule.Builder().build())
                .build();
    }

    /** Builds an active proposition in the context "acme" with fixed times. */
    private static Proposition acmeProposition(String id) {
        Instant now = Instant.parse("2026-01-02T00:00:00Z");
        return Proposition.create(
                id,
                "acme",
                "Alice likes tea",
                List.of(),
                0.8,
                0.1,
                0.5,
                null,
                List.of(),
                now,
                now,
                now,
                PropositionStatus.ACTIVE
        );
    }

    @Test
    void hostJackson3MapperRoundTripsAProposition() {
        JsonMapper host = hostMapper();
        Proposition proposition = acmeProposition("jackson3-1");

        String json = host.writeValueAsString(proposition);
        Proposition restored = host.readValue(json, Proposition.class);

        assertEquals(proposition.getId(), restored.getId());
        assertEquals(proposition.getText(), restored.getText());
        assertEquals("acme", restored.getContextIdValue());
        assertEquals(proposition.getCreated(), restored.getCreated());
    }

    @Test
    void fileStoreRoundTripsAPropositionFromJava(@TempDir Path dir) {
        Path file = dir.resolve("propositions.json");
        Proposition proposition = acmeProposition("jackson3-file-1");

        new JsonFilePropositionRepository(file).save(proposition);

        Proposition reloaded = new JsonFilePropositionRepository(file).findById("jackson3-file-1");
        assertNotNull(reloaded);
        assertEquals(proposition, reloaded);
    }
}
