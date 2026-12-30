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
import com.embabel.dice.proposition.StandingVocabulary
import com.embabel.dice.storage.model.PropositionView
import org.drivine.connection.DatabaseType
import org.drivine.manager.DelegatingPersistenceManager
import org.drivine.manager.PersistenceManager
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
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

/** The active transaction bound to the graph manager also covers native (non-Spring) callers. */
internal fun PersistenceManager.hasCurrentDrivineTransaction(): Boolean =
    (this as? DelegatingPersistenceManager)?.contextHolder?.currentTransaction != null

/** Holds the first view load and all dependent SQLite reads in one transaction, also for manual wiring. */
internal class PropositionReadSnapshot(
    private val persistence: PersistenceManager,
    transactionManager: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactionManager).apply { isReadOnly = true }

    fun <T> read(action: () -> T): T {
        if (persistence.type != DatabaseType.SQLITE || persistence.hasCurrentDrivineTransaction()) return action()
        return transaction.execute { ReadResult(action()) }!!.value
    }

    // A missing proposition is a legitimate nullable result from the callback.
    private class ReadResult<T>(val value: T)
}

/**
 * Drivine reads temporal values in an untyped SQLite property bag as strings. A subsequent save
 * would write the string back and a temporal predicate would stop matching the proposition.
 * A stored temporal compares unequal to its ISO string in Cypher, but the driver reads it as
 * that same string. Check both conditions before restoring it. The only parameter for a value
 * is the original text, so any string the caller could save can be read back.
 */
internal fun PersistenceManager.readPropositions(
    views: List<PropositionView>,
    standings: StandingVocabulary = StandingVocabulary.DEFAULT,
): List<Proposition> {
    val propositions = views.map { PropositionGraphMapper.toProposition(it, standings) }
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
            WHERE stored <> candidate.text
            RETURN DISTINCT {ordinal: candidate.ordinal, observed: stored} AS entry
            """.trimIndent(),
        ).bind(mapOf("candidates" to candidates.mapIndexed { ordinal, candidate -> candidate.binding(ordinal) }))
            .transform(Map::class.java),
    )
    val restored = matches.mapNotNull { match ->
        val candidate = candidates[(match["ordinal"] as Number).toInt()]
        candidate.takeIf { match["observed"] == it.text }
    }.groupBy { it.row }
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
        "ordinal" to ordinal,
    )
}

private fun temporalScalar(text: String): Any? {
    val first = text.firstOrNull() ?: return null
    if (!first.isDigit() && first !in "+-P") return null
    return try {
        when {
            text.startsWith("P") || text.startsWith("-P") ->
                if ('T' in text) Duration.parse(text) else calendarPeriod(text)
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
        null
    }
}

// Drivine normalizes a period's total months into years and months. A valid Period may then
// have more than Int.MAX_VALUE years on disk. Carry those excess years back into the month field.
private val calendarParts = Regex("""P(?:(-?\d+)Y)?(?:(-?\d+)M)?(?:(-?\d+)D)?""")

private fun calendarPeriod(text: String): Period? {
    val parts = calendarParts.matchEntire(text)?.groupValues ?: return null
    fun component(index: Int) = parts[index].ifEmpty { "0" }.toLongOrNull()
    val years = component(1) ?: return null
    val months = component(2) ?: return null
    val days = component(3) ?: return null
    val representableYears = years.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())
    val extraMonths = Math.multiplyExact(years - representableYears, 12L)
    return Period.of(representableYears.toInt(), Math.toIntExact(Math.addExact(months, extraMonths)), Math.toIntExact(days))
}
