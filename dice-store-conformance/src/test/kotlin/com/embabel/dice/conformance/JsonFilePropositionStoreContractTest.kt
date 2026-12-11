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
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.PropositionQuery
import com.embabel.dice.proposition.PropositionStore
import com.embabel.dice.proposition.store.JsonFilePropositionRepository
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/** Runs the proposition store contract against the JSON file store, each test on a fresh file. */
class JsonFilePropositionStoreContractTest : AbstractPropositionStoreContractTest() {

    @TempDir
    lateinit var dir: Path

    override fun store(): PropositionStore = JsonFilePropositionRepository(dir.resolve("propositions.json"))

    @Test
    fun `a metadata filter still holds after the file is reopened`() {
        val file = dir.resolve("reopened.json")
        val context = ContextId("json-reopen")
        val first = JsonFilePropositionRepository(file)
        val repoA = first.save(
            Proposition(
                contextId = context,
                text = "reopened repo a",
                mentions = emptyList(),
                confidence = 0.9,
                metadata = mapOf("repo" to "a", "rank" to 7),
            ),
        )
        first.save(
            Proposition(
                contextId = context,
                text = "reopened repo b",
                mentions = emptyList(),
                confidence = 0.9,
                metadata = mapOf("repo" to "b"),
            ),
        )

        val reopened = JsonFilePropositionRepository(file)
        val base = PropositionQuery.forContextId(context)

        assertEquals(setOf(repoA.id), reopened.query(base.withMetadata("repo", "a")).map { it.id }.toSet())
        // The rank went into the file as the number 7, so it still cannot equal the String "7".
        assertEquals(emptySet<String>(), reopened.query(base.withMetadata("rank", "7")).map { it.id }.toSet())
    }
}
