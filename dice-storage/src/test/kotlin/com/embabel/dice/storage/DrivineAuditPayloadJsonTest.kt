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
import org.junit.jupiter.api.Assertions.assertEquals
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
}
