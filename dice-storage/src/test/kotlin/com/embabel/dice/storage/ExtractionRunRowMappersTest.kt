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
package com.embabel.dice.storage

import com.embabel.agent.core.ContextId
import com.embabel.dice.proposition.extraction.ExtractionFailure
import com.embabel.dice.proposition.extraction.ExtractionFailureCode
import com.embabel.dice.proposition.extraction.ExtractionFailureMeasure
import com.embabel.dice.proposition.extraction.ExtractionFailureQuantity
import com.embabel.dice.proposition.extraction.ExtractionFailureStage
import com.embabel.dice.proposition.extraction.ExtractionInvocationId
import com.embabel.dice.proposition.extraction.ExtractionInvocationRecord
import com.embabel.dice.proposition.extraction.ExtractionModelUsage
import com.embabel.dice.proposition.extraction.ExtractionProviderResponseFacts
import com.embabel.dice.proposition.extraction.ExtractionRequestedModelConfig
import com.embabel.dice.proposition.extraction.ExtractionRun
import com.embabel.dice.proposition.extraction.ExtractionRunCounts
import com.embabel.dice.proposition.extraction.ExtractionRunFingerprint
import com.embabel.dice.proposition.extraction.ExtractionRunLineage
import com.embabel.dice.proposition.extraction.ExtractionRunRef
import com.embabel.dice.proposition.extraction.ExtractionRunStatus
import com.embabel.dice.provenance.SourceRevisionRef
import com.fasterxml.jackson.databind.ObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant

/**
 * Proves the header and invocation fingerprints are functions of the record's content alone — not
 * of a JSON serializer's own behaviour — which is the defect a reviewer found in the raw
 * `objectMapper.writeValueAsString` version: two writes of the same logical state could digest
 * differently if a serializer or a `Map` implementation changed underneath them, turning a correct
 * retry into a rejected conflict.
 */
class ExtractionRunRowMappersTest {

    private val startedAt: Instant = Instant.parse("2026-08-31T10:15:30Z")

    private fun run(counts: Int = 0) = ExtractionRun(
        contextId = ContextId("tenant"),
        lineage = ExtractionRunLineage.root(ExtractionRunRef("run-1")),
        status = ExtractionRunStatus.RUNNING,
        startedAt = startedAt,
    )

    /** One attempt carrying usage and provider-response facts, so both JSON columns are written. */
    private fun invocationWithJson() = ExtractionInvocationRecord(
        id = ExtractionInvocationId.planned(0),
        configuredService = "service-a",
        startedAt = startedAt,
        usage = ExtractionModelUsage(inputTokens = 120, outputTokens = 30, totalTokens = 150, reasoningTokens = 0),
        providerResponse = ExtractionProviderResponseFacts(
            responseModel = "model-x-2026-08",
            responseId = "resp-1",
            finishReason = "stop",
        ),
    )

    /** The plain run above plus every header field that is stored as JSON. */
    private fun runWithJson() = ExtractionRun(
        contextId = ContextId("tenant"),
        lineage = ExtractionRunLineage.root(ExtractionRunRef("run-1")),
        status = ExtractionRunStatus.RUNNING,
        startedAt = startedAt,
        sourceRevisions = listOf(SourceRevisionRef("doc-a", "rev-1"), SourceRevisionRef("doc-b", "rev-7")),
        requestedModel = ExtractionRequestedModelConfig(
            modelRole = "extractor",
            requestedModel = "model-x",
            temperature = 0.7,
            topP = 0.95,
            maxTokens = 2048,
            timeout = Duration.ofSeconds(30),
        ),
        invocations = listOf(invocationWithJson()),
        failures = listOf(
            ExtractionFailure(
                code = ExtractionFailureCode.MODEL_TIMEOUT,
                stage = ExtractionFailureStage.MODEL_CALL,
                providerStatus = 504,
                measure = ExtractionFailureMeasure(ExtractionFailureQuantity.ELAPSED_MILLIS, 30_000),
                at = Instant.parse("2026-08-31T10:16:00Z"),
                invocation = ExtractionInvocationId.planned(0),
            ),
        ),
    )

    @Test
    fun `I1a a root run's lineage key is byte for byte what DICE has always stored`() {
        val lineage = ExtractionRunLineage.root(ExtractionRunRef("run-1"))

        assertEquals(
            """{"runId":"run-1","rootRunId":"run-1","parentRunId":null,"supersedesRunId":null,"passIndex":0}""",
            ExtractionRunRowMapper.lineageKeyOf(lineage),
        )
    }

    @Test
    fun `I1b a lineage key full of characters JSON must escape matches what Jackson 2 wrote`() {
        val runId = "r\"\\/é \u0001😀"
        val lineage = ExtractionRunLineage.fromStoredFields(
            runRef = ExtractionRunRef(runId),
            rootRunRef = ExtractionRunRef("root-1"),
            parentRunRef = ExtractionRunRef("parent-1"),
            supersedesRunRef = ExtractionRunRef("superseded-1"),
            passIndex = 3,
        )
        // Rows already in the graph carry the key Jackson 2 wrote. A one-byte difference makes a
        // re-save of a running run throw a conflict and makes the row unreadable.
        val writtenByJackson2 = ObjectMapper().writeValueAsString(
            linkedMapOf(
                "runId" to runId,
                "rootRunId" to "root-1",
                "parentRunId" to "parent-1",
                "supersedesRunId" to "superseded-1",
                "passIndex" to 3,
            ),
        )

        assertEquals(writtenByJackson2, ExtractionRunRowMapper.lineageKeyOf(lineage))
    }

    @Test
    fun `I2 a run header's JSON columns and fingerprint are byte for byte what DICE has always stored`() {
        val header = ExtractionRunRowMapper.headerBindMap(runWithJson())

        // Captured from the Jackson 2 writer. A re-save compares the fingerprint against the one an
        // earlier write stored, so any byte that moves here turns a no-op save into a conflict.
        assertEquals(
            """[{"sourceKey":"doc-a","sourceRevision":"rev-1"},{"sourceKey":"doc-b","sourceRevision":"rev-7"}]""",
            header["sourceRevisions"],
        )
        assertEquals(
            """{"modelRole":"extractor","requestedModel":"model-x","temperature":0.7,"topP":0.95,""" +
                """"topK":null,"maxTokens":2048,"presencePenalty":null,"frequencyPenalty":null,""" +
                """"thinkingFingerprint":null,"selectionFingerprint":null,"timeout":"PT30S"}""",
            header["requestedModel"],
        )
        assertEquals(
            """[{"code":"MODEL_TIMEOUT","stage":"MODEL_CALL","providerStatus":504,""" +
                """"measureQuantity":"ELAPSED_MILLIS","measureValue":30000,"at":"2026-08-31T10:16:00Z",""" +
                """"invocationIndex":0,"attempt":1}]""",
            header["failures"],
        )
        assertEquals(
            "319b6bc3d910e57b166ef96a1d01d980a101787a927698fd7f77e2917281b61f",
            ExtractionRunRowMapper.headerFingerprint(header),
        )

        // And the stored JSON reads back as the run that wrote it.
        val row = header + mapOf("contextId" to "tenant", "runId" to "run-1", "version" to 0L)
        val read = ExtractionRunRowMapper.fromRow(row, listOf(invocationWithJson()))
        assertEquals(runWithJson().sourceRevisions, read.sourceRevisions)
        assertEquals(runWithJson().requestedModel, read.requestedModel)
        assertEquals(runWithJson().failures, read.failures)
    }

    @Test
    fun `I2 an invocation's JSON columns and fingerprint are byte for byte what DICE has always stored`() {
        val bound = ExtractionInvocationRowMapper.bindMap(invocationWithJson())

        assertEquals(
            """{"inputTokens":120,"outputTokens":30,"totalTokens":150,"cachedInputTokens":null,"reasoningTokens":0}""",
            bound["usage"],
        )
        assertEquals(
            """{"responseModel":"model-x-2026-08","responseId":"resp-1","finishReason":"stop","systemFingerprint":null}""",
            bound["providerResponse"],
        )
        assertEquals(
            "231a0ac981b93ab04274238cd06fcfcf2200cd55b6db5afd73af7d3e4e9d3ee8",
            ExtractionInvocationRowMapper.fingerprint(invocationWithJson()),
        )

        assertEquals(invocationWithJson(), ExtractionInvocationRowMapper.fromRow(bound))
    }

    @Test
    fun `headerFingerprint does not move when the bind map is rebuilt with a different key order`() {
        val header = ExtractionRunRowMapper.headerBindMap(run())
        // Same entries, a different iteration order — what a HashMap vs a LinkedHashMap, or a
        // future refactor of headerBindMap's own field-adding order, would produce for equal data.
        val reordered = LinkedHashMap(header.entries.sortedBy { it.key }.associate { it.key to it.value })

        assertEquals(
            ExtractionRunRowMapper.headerFingerprint(header),
            ExtractionRunRowMapper.headerFingerprint(reordered),
        )
    }

    @Test
    fun `headerFingerprint is unaffected by the Map implementation carrying the same entries`() {
        val header = ExtractionRunRowMapper.headerBindMap(run())
        val asHashMap = HashMap(header)
        val asTreeMap = header.entries.associateTo(sortedMapOf()) { it.key to it.value }

        val baseline = ExtractionRunRowMapper.headerFingerprint(header)
        assertEquals(baseline, ExtractionRunRowMapper.headerFingerprint(asHashMap))
        assertEquals(baseline, ExtractionRunRowMapper.headerFingerprint(asTreeMap))
    }

    @Test
    fun `headerFingerprint changes when a header field genuinely changes`() {
        val a = ExtractionRunRowMapper.headerFingerprint(ExtractionRunRowMapper.headerBindMap(run()))
        val changed = run().let { base ->
            ExtractionRun(
                contextId = base.contextId,
                lineage = base.lineage,
                status = base.status,
                startedAt = base.startedAt,
                counts = ExtractionRunCounts(propositionsPersisted = 7),
            )
        }
        val b = ExtractionRunRowMapper.headerFingerprint(ExtractionRunRowMapper.headerBindMap(changed))

        assertNotEquals(a, b)
    }

    @Test
    fun `invocation fingerprint does not move when the bind map is rebuilt with a different key order`() {
        val record = ExtractionInvocationRecord(
            id = ExtractionInvocationId.planned(0),
            configuredService = "service-a",
        )
        val bound = ExtractionInvocationRowMapper.bindMap(record)
        val reordered = LinkedHashMap(bound.entries.sortedBy { it.key }.associate { it.key to it.value })

        assertEquals(
            invocationFingerprintOf(bound),
            invocationFingerprintOf(reordered),
        )
    }

    @Test
    fun `invocation fingerprint changes when the record genuinely changes`() {
        val a = ExtractionInvocationRowMapper.fingerprint(
            ExtractionInvocationRecord(id = ExtractionInvocationId.planned(0), configuredService = "service-a"),
        )
        val b = ExtractionInvocationRowMapper.fingerprint(
            ExtractionInvocationRecord(id = ExtractionInvocationId.planned(0), configuredService = "service-b"),
        )

        assertNotEquals(a, b)
    }

    /** Runs a bind map through the same digest [ExtractionInvocationRowMapper.fingerprint] uses. */
    private fun invocationFingerprintOf(bound: Map<String, Any?>): String =
        ExtractionRunFingerprint.ofFields(
            ExtractionRunFingerprint.INVOCATION_VERSION,
            bound.mapValues { (_, value) -> value?.toString() },
        )
}
