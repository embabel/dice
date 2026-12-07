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

import com.embabel.dice.proposition.Proposition
import com.embabel.dice.storage.model.PropositionView
import org.drivine.connection.DatabaseType
import org.drivine.manager.PersistenceManager
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetTime
import java.time.Period
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/**
 * Drivine reads temporal values in an untyped SQLite property bag as strings. A subsequent save
 * would write the string back and a temporal predicate would stop matching the proposition.
 * Only restore a possible temporal value when the original stored property equals the typed
 * binding. An ISO string supplied as text therefore stays text, even under the same metadata key.
 */
internal fun PersistenceManager.readPropositions(views: List<PropositionView>): List<Proposition> {
    val propositions = views.map(PropositionGraphMapper::toProposition)
    if (type != DatabaseType.SQLITE) return propositions
    val candidates = buildList {
        propositions.forEachIndexed { row, proposition ->
            proposition.metadata.forEach { (key, value) ->
                fun consider(item: Any?, slot: Int?) {
                    if (item is String) {
                        temporalScalar(item)?.let { add(MetadataCandidate(row, proposition, key, slot, item, it)) }
                    }
                }
                if (value is List<*>) value.forEachIndexed { slot, item -> consider(item, slot) }
                else consider(value, null)
            }
        }
    }
    if (candidates.isEmpty()) return propositions

    val matches = query(
        cypherQuery(
            """
            UNWIND ${'$'}candidates AS candidate
            MATCH (p:Proposition {id: candidate.id, contextId: candidate.contextId})
            WITH candidate, CASE WHEN candidate.slot IS NULL THEN p[candidate.key]
                                 ELSE p[candidate.key][candidate.slot] END AS stored
            WHERE stored = candidate.typed AND stored <> candidate.text
            RETURN DISTINCT candidate.ordinal AS ordinal
            """.trimIndent(),
        ).bind(mapOf("candidates" to candidates.mapIndexed { ordinal, candidate -> candidate.binding(ordinal) }))
            .transform(Number::class.java),
    )
    val restored = matches.map { candidates[it.toInt()] }.groupBy { it.row }
    return propositions.mapIndexed { row, proposition ->
        val values = restored[row] ?: return@mapIndexed proposition
        val metadata = proposition.metadata.toMutableMap()
        for ((key, entries) in values.groupBy { it.key }) {
            val original = metadata.getValue(key)
            metadata[key] = if (original is List<*>) {
                original.toMutableList().apply { entries.forEach { this[it.slot!!] = it.typed } }
            } else {
                entries.single().typed
            }
        }
        proposition.copy(metadata = metadata)
    }
}

private data class MetadataCandidate(
    val row: Int,
    val proposition: Proposition,
    val key: String,
    val slot: Int?,
    val text: String,
    val typed: Any,
) {
    fun binding(ordinal: Int) = mapOf(
        "id" to proposition.id,
        "contextId" to proposition.contextId.value,
        "key" to "metadata.$key",
        "slot" to slot,
        "text" to text,
        "typed" to typed,
        "ordinal" to ordinal,
    )
}

private fun temporalScalar(text: String): Any? {
    val first = text.firstOrNull() ?: return null
    if (!first.isDigit() && first !in "+-P") return null
    return try {
        when {
            text.startsWith("P") || text.startsWith("-P") ->
                if ('T' in text) Duration.parse(text) else Period.parse(text)
            'T' in text -> {
                val parsed = DateTimeFormatter.ISO_DATE_TIME.parseBest(text, ZonedDateTime::from, LocalDateTime::from)
                if (parsed is ZonedDateTime && parsed.offset == ZoneOffset.UTC) parsed.toInstant() else parsed
            }
            ':' in text -> DateTimeFormatter.ISO_TIME.parseBest(text, OffsetTime::from, LocalTime::from)
            else -> LocalDate.parse(text)
        }
    } catch (_: DateTimeParseException) {
        null
    } catch (_: ArithmeticException) {
        // Period.parse converts weeks to days with checked integer arithmetic.
        null
    }
}
