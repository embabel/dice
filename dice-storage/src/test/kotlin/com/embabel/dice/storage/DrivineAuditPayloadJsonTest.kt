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

import com.embabel.dice.audit.AuditActorRef
import com.embabel.dice.audit.AuditAttribution
import com.embabel.dice.audit.AuditEntry
import com.embabel.dice.audit.AuditKind
import com.embabel.dice.audit.AuditRunKind
import com.embabel.dice.audit.AuditRunRef
import com.embabel.dice.audit.AuditedProposition
import com.embabel.dice.proposition.PropositionStatus
import com.embabel.dice.temporal.TemporalMetadata
import com.fasterxml.jackson.annotation.JsonAutoDetect
import com.fasterxml.jackson.annotation.PropertyAccessor
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.module.kotlin.readValue
import java.time.Instant

/**
 * Pins the exact JSON the Drivine audit log stores for baselines and entries, so payloads already
 * written to a graph keep reading back and new ones are written the same way.
 */
class DrivineAuditPayloadJsonTest {

    private val observedAt = Instant.parse("2026-01-01T00:00:00.5Z")

    private val baseline = listOf(
        AuditedProposition(
            "legacy-proposition", "legacy-context", "A saved fact survives the upgrade",
            PropositionStatus.ACTIVE, 0.8, 0.5, false,
            TemporalMetadata(observedAt = observedAt, supersedes = listOf("older-proposition")),
        ),
    )

    private val baselineJson =
        """[{"id":"legacy-proposition","contextId":"legacy-context","text":"A saved fact survives the upgrade",""" +
            """"status":"ACTIVE","confidence":0.8,"importance":0.5,"pinned":false,""" +
            """"temporal":{"observedAt":1767225600.500000000,"validFrom":null,"validTo":null,""" +
            """"invalidatedAt":null,"supersedes":["older-proposition"],"contradicts":[]}}]"""

    private val entry = AuditEntry(
        AuditKind.CREATED, "p1", null,
        AuditedProposition(
            "p1", "ctx", "t", PropositionStatus.ACTIVE, 0.8, 0.5, false,
            TemporalMetadata(observedAt = observedAt, supersedes = listOf("a")),
        ),
        AuditAttribution(AuditActorRef("actor-1"), AuditRunRef(AuditRunKind.EXTRACTION, "run-1"), "why"),
    )

    private val entryJson =
        """{"kind":"CREATED","propositionId":"p1","before":null,""" +
            """"after":{"id":"p1","contextId":"ctx","text":"t","status":"ACTIVE","confidence":0.8,""" +
            """"importance":0.5,"pinned":false,"temporal":{"observedAt":1767225600.500000000,""" +
            """"validFrom":null,"validTo":null,"invalidatedAt":null,"supersedes":["a"],"contradicts":[]}},""" +
            """"attribution":{"actor":{"token":"actor-1"},"run":{"kind":"EXTRACTION","id":"run-1"},""" +
            """"reason":"why"},"erasedRecordCount":null,"erasedBaselineCount":null}"""

    @Test
    fun `E1 a baseline is written in the stored format`() {
        assertEquals(baselineJson, auditPayloadMapper.writeValueAsString(baseline))
    }

    @Test
    fun `E2 a stored baseline reads back unchanged`() {
        assertEquals(baseline, auditPayloadMapper.readValue<List<AuditedProposition>>(baselineJson))
    }

    @Test
    fun `E3 a baseline with an unknown temporal field is refused`() {
        val withFutureField = baselineJson.replace(""""contradicts":[]}""", """"contradicts":[],"future":1}""")
        assertTrue(withFutureField.contains(""""future":1"""))

        val failure = assertThrows<Exception> {
            auditPayloadMapper.readValue<List<AuditedProposition>>(withFutureField)
        }
        assertTrue(failure.message.orEmpty().contains("\"future\""), failure.message)
    }

    @Test
    fun `E4 an entry is written in the stored format and reads back unchanged`() {
        assertEquals(entryJson, auditPayloadMapper.writeValueAsString(entry))
        assertEquals(entry, auditPayloadMapper.readValue<AuditEntry>(entryJson))
    }

    @Test
    fun `E5 a baseline with a null pinned flag still reads`() {
        val withNullPinned = baselineJson.replace(""""pinned":false""", """"pinned":null""")
        assertTrue(withNullPinned.contains(""""pinned":null"""))

        assertEquals(baseline, auditPayloadMapper.readValue<List<AuditedProposition>>(withNullPinned))
    }

    @Test
    fun `E6 a baseline and an entry Jackson 2 wrote with millisecond timestamps read back unchanged`() {
        val millisecondMapper = jackson2AuditMapper().disable(SerializationFeature.WRITE_DATE_TIMESTAMPS_AS_NANOSECONDS)
        val baselinePayload = millisecondMapper.writeValueAsString(baseline)
        val entryPayload = millisecondMapper.writeValueAsString(entry)
        for (payload in listOf(baselinePayload, entryPayload)) {
            assertTrue(payload.contains(""""observedAt":1767225600500"""), payload)
            assertFalse(payload.contains("1767225600.5"), payload)
        }

        assertEquals(baseline, auditPayloadMapper.readValue<List<AuditedProposition>>(baselinePayload))
        assertEquals(entry, auditPayloadMapper.readValue<AuditEntry>(entryPayload))
    }

    @Test
    fun `E7 a whole-second baseline the stock Jackson 2 mapper wrote reads back exactly`() {
        val wholeSecond = baseline.map {
            it.copy(temporal = it.temporal?.copy(observedAt = Instant.parse("2026-01-02T03:04:05Z")))
        }
        val payload = jackson2AuditMapper().writeValueAsString(wholeSecond)
        assertTrue(payload.contains(""""observedAt":1767323045.000000000"""), payload)

        assertEquals(wholeSecond, auditPayloadMapper.readValue<List<AuditedProposition>>(payload))
    }

    /**
     * Builds the Jackson 2 mapper the audit log stored its payloads with before it moved to Jackson 3.
     *
     * @return a new mapper that reads and writes fields only
     */
    private fun jackson2AuditMapper(): ObjectMapper = jacksonObjectMapper().findAndRegisterModules()
        .setVisibility(PropertyAccessor.GETTER, JsonAutoDetect.Visibility.NONE)
        .setVisibility(PropertyAccessor.IS_GETTER, JsonAutoDetect.Visibility.NONE)
        .setVisibility(PropertyAccessor.FIELD, JsonAutoDetect.Visibility.ANY)
}
