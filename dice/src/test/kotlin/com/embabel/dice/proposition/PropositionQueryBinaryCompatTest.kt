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
package com.embabel.dice.proposition

import com.embabel.agent.core.ContextId
import com.embabel.dice.proposition.PropositionQuery.OrderBy
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.time.Instant
import kotlin.jvm.internal.DefaultConstructorMarker

/**
 * Calls the constructor and copy signatures that existed before [PropositionQuery.metadataEquals]
 * was added, the way already-compiled Kotlin code does, and checks every field lands where it should.
 */
class PropositionQueryBinaryCompatTest {

    private val markerType = DefaultConstructorMarker::class.java

    // One distinct non-default value per old parameter, in declaration order. On the JVM the
    // contextId is a plain String because ContextId is an inline class.
    private val oldArgs: Array<Any?> = arrayOf(
        "ctx-compat",
        "entity-compat",
        listOf("any-1", "any-2"),
        listOf("all-1"),
        setOf(PropositionStatus.SUPERSEDED),
        2,
        8,
        Instant.ofEpochSecond(1_000),
        Instant.ofEpochSecond(2_000),
        Instant.ofEpochSecond(3_000),
        Instant.ofEpochSecond(4_000),
        Instant.ofEpochSecond(5_000),
        Instant.ofEpochSecond(6_000),
        0.11,
        0.22,
        Instant.ofEpochSecond(7_000),
        7.25,
        0.33,
        4,
        0.44,
        true,
        OrderBy.CREATED_DESC,
        9,
        0.55,
    )

    // The query the old arguments describe, built through the current constructor.
    private val expectedFromOldArgs = PropositionQuery(
        contextId = ContextId("ctx-compat"),
        entityId = "entity-compat",
        anyEntityIds = listOf("any-1", "any-2"),
        allEntityIds = listOf("all-1"),
        statuses = setOf(PropositionStatus.SUPERSEDED),
        minLevel = 2,
        maxLevel = 8,
        createdAfter = Instant.ofEpochSecond(1_000),
        createdBefore = Instant.ofEpochSecond(2_000),
        revisedAfter = Instant.ofEpochSecond(3_000),
        revisedBefore = Instant.ofEpochSecond(4_000),
        accessedAfter = Instant.ofEpochSecond(5_000),
        accessedBefore = Instant.ofEpochSecond(6_000),
        minConfidence = 0.11,
        minEffectiveConfidence = 0.22,
        effectiveConfidenceAsOf = Instant.ofEpochSecond(7_000),
        decayK = 7.25,
        minImportance = 0.33,
        minReinforceCount = 4,
        minTrustScore = 0.44,
        pinned = true,
        orderBy = OrderBy.CREATED_DESC,
        limit = 9,
        belowEffectiveConfidence = 0.55,
    )

    private fun oldConstructor(): Constructor<*> = PropositionQuery::class.java.declaredConstructors.single {
        it.parameterCount == 25 && it.parameterTypes[24] == markerType
    }.apply { isAccessible = true }

    private fun oldDefaultsConstructor(): Constructor<*> = PropositionQuery::class.java.declaredConstructors.single {
        it.parameterCount == 26 &&
            it.parameterTypes[24] == Int::class.javaPrimitiveType &&
            it.parameterTypes[25] == markerType
    }.apply { isAccessible = true }

    private fun oldCopy(): Method = PropositionQuery::class.java.declaredMethods.single {
        it.name == "copy-sUir1DM" && it.parameterCount == 24
    }.apply { isAccessible = true }

    private fun oldCopyDefaults(): Method = PropositionQuery::class.java.declaredMethods.single {
        it.name == "copy-sUir1DM\$default"
    }.apply { isAccessible = true }

    private fun assertOldFields(query: PropositionQuery) {
        assertAll(
            { assertEquals("ctx-compat", query.contextId?.value) },
            { assertEquals("entity-compat", query.entityId) },
            { assertEquals(listOf("any-1", "any-2"), query.anyEntityIds) },
            { assertEquals(listOf("all-1"), query.allEntityIds) },
            { assertEquals(setOf(PropositionStatus.SUPERSEDED), query.statuses) },
            { assertEquals(2, query.minLevel) },
            { assertEquals(8, query.maxLevel) },
            { assertEquals(Instant.ofEpochSecond(1_000), query.createdAfter) },
            { assertEquals(Instant.ofEpochSecond(2_000), query.createdBefore) },
            { assertEquals(Instant.ofEpochSecond(3_000), query.revisedAfter) },
            { assertEquals(Instant.ofEpochSecond(4_000), query.revisedBefore) },
            { assertEquals(Instant.ofEpochSecond(5_000), query.accessedAfter) },
            { assertEquals(Instant.ofEpochSecond(6_000), query.accessedBefore) },
            { assertEquals(0.11, query.minConfidence) },
            { assertEquals(0.22, query.minEffectiveConfidence) },
            { assertEquals(Instant.ofEpochSecond(7_000), query.effectiveConfidenceAsOf) },
            { assertEquals(7.25, query.decayK) },
            { assertEquals(0.33, query.minImportance) },
            { assertEquals(4, query.minReinforceCount) },
            { assertEquals(0.44, query.minTrustScore) },
            { assertEquals(true, query.pinned) },
            { assertEquals(OrderBy.CREATED_DESC, query.orderBy) },
            { assertEquals(9, query.limit) },
            { assertEquals(0.55, query.belowEffectiveConfidence) },
        )
    }

    @Test
    fun `E1 old constructor sets every field and leaves the metadata filter empty`() {
        assertNotEquals(Proposition.DEFAULT_DECAY_K, 7.25)

        val query = oldConstructor().newInstance(*oldArgs, null) as PropositionQuery

        assertOldFields(query)
        assertNull(query.metadataEquals)
        assertEquals(expectedFromOldArgs, query)
    }

    @Test
    fun `E2 old defaults constructor with every mask bit set equals the default query`() {
        // Every bit set tells the constructor to ignore the passed argument and use the default,
        // so the non-default values passed here must not leak through.
        val allDefaults = (1 shl 24) - 1

        val query = oldDefaultsConstructor().newInstance(*oldArgs, allDefaults, null) as PropositionQuery

        assertEquals(PropositionQuery(), query)
    }

    @Test
    fun `E3 old copy keeps the metadata filter and changes the given fields`() {
        val filter = mapOf("source" to "import")
        val original = PropositionQuery(contextId = ContextId("before"), limit = 1, metadataEquals = filter)

        val copied = oldCopy().invoke(original, *oldArgs) as PropositionQuery

        assertOldFields(copied)
        assertEquals(filter, copied.metadataEquals)
        assertEquals(expectedFromOldArgs.copy(metadataEquals = filter), copied)
    }

    @Test
    fun `E3 old copy with defaults changes only the unmasked field and keeps the metadata filter`() {
        val filter = mapOf("source" to "import")
        val original = PropositionQuery(contextId = ContextId("before"), limit = 1, metadataEquals = filter)
        // A cleared bit means the caller passed that argument; here only limit, parameter 22.
        val onlyLimitGiven = ((1 shl 24) - 1) and (1 shl 22).inv()

        val copied = oldCopyDefaults().invoke(null, original, *oldArgs, onlyLimitGiven, null) as PropositionQuery

        assertEquals(original.copy(limit = 9), copied)
        assertEquals(filter, copied.metadataEquals)
    }
}
