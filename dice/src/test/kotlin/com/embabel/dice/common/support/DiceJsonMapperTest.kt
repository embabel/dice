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
package com.embabel.dice.common.support

import com.embabel.dice.proposition.Proposition
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadConstraints
import tools.jackson.databind.exc.UnrecognizedPropertyException
import tools.jackson.module.kotlin.readValue
import java.math.BigInteger
import java.time.Duration
import java.time.Instant

/**
 * Checks that the Jackson 3 mapper writes and reads JSON exactly as DICE's Jackson 2 mappers did.
 */
class DiceJsonMapperTest {

    data class Sample(val b: String, val a: String) {
        val z: String get() = "z"
        val c: String get() = "c"
    }

    class Opaque(private val secret: String)

    data class Holder(val items: List<String>, val meta: Map<String, Any>, val n: Int)

    enum class Shade {
        DARK;

        override fun toString() = "dark-shade"
    }

    private val mapper = diceJsonMapper()

    @Test
    fun `E1 an instant writes as epoch seconds with nanoseconds`() {
        val json = mapper.writeValueAsString(Instant.parse("2026-01-02T03:04:05.123456789Z"))

        assertEquals("1767323045.123456789", json)
    }

    @Test
    fun `E2 properties keep declaration order instead of sorting alphabetically`() {
        val sample = Sample(b = "1", a = "2")
        val json = mapper.writeValueAsString(sample)

        // The getter-only properties follow the JVM's method order, so compare with Jackson 2 in this same JVM.
        assertEquals(jacksonObjectMapper().writeValueAsString(sample), json)
        assertTrue(json.startsWith("""{"b":"1","a":"2","""), json)
    }

    @Test
    fun `E3 a linked hash map keeps insertion order`() {
        val map = LinkedHashMap<String, Int>()
        map["z"] = 1
        map["a"] = 2
        map["m"] = 3

        assertEquals("""{"z":1,"a":2,"m":3}""", mapper.writeValueAsString(map))
    }

    @Test
    fun `E4 nulls in collections, maps and primitives read without failing`() {
        val holder = mapper.readValue("""{"items":[null],"meta":{"k":null},"n":null}""", Holder::class.java)

        assertEquals(listOf<Any?>(null), holder.items as List<Any?>)
        assertTrue(holder.meta.containsKey("k"))
        assertNull((holder.meta as Map<String, Any?>)["k"])
        assertEquals(0, holder.n)
    }

    @Test
    fun `E5 an untyped duration writes as seconds with nanoseconds`() {
        val json = mapper.writeValueAsString(mapOf("d" to Duration.ofMillis(5500)))

        assertEquals("""{"d":5.500000000}""", json)
    }

    @Test
    fun `E6 an instant held in a map writes as epoch seconds with nanoseconds`() {
        val map: Map<String, Any> = mapOf("i" to Instant.parse("2026-01-02T03:04:05.5Z"))

        assertEquals("""{"i":1767323045.500000000}""", mapper.writeValueAsString(map))
    }

    @Test
    fun `E7 an enum writes and reads by name, not by toString`() {
        assertEquals("\"DARK\"", mapper.writeValueAsString(Shade.DARK))
        assertEquals(Shade.DARK, mapper.readValue("\"DARK\"", Shade::class.java))
    }

    @Test
    fun `E8 characters outside the basic plane write as an escaped surrogate pair in UTF-8 bytes`() {
        val bytes = mapper.writeValueAsBytes(mapOf("t" to "smile 😀"))
        val json = String(bytes, Charsets.UTF_8)

        assertEquals("{\"t\":\"smile \\uD83D\\uDE00\"}", json)
        assertFalse(json.contains("😀"))
    }

    @Test
    fun `E10 a value with no properties at all fails the write, while a Kotlin class writes as Jackson 2 wrote it`() {
        assertThrows(JacksonException::class.java) {
            mapper.writeValueAsString(mapOf("o" to Any()))
        }

        assertEquals(
            jacksonObjectMapper().writeValueAsString(mapOf("o" to Opaque("x"))),
            mapper.writeValueAsString(mapOf("o" to Opaque("x"))),
        )
    }

    @Test
    fun `E11 the file mapper reads nesting deeper than the default mapper allows`() {
        val deep = "[".repeat(510) + "]".repeat(510)

        diceFileJsonMapper().readTree(deep)
        assertThrows(JacksonException::class.java) {
            diceJsonMapper().readTree(deep)
        }
    }

    @Test
    fun `E17 the file mapper reads a Jackson 2 store file and refuses one with an unknown nested field`() {
        val fixture = checkNotNull(javaClass.getResourceAsStream("/compat/propositions-jackson2.json")) {
            "missing compat fixture"
        }.use { String(it.readAllBytes(), Charsets.UTF_8) }
        val withUnknownField = fixture.replace("\"contentHash\":null", "\"checksumV2\":1,\"contentHash\":null")
        assertNotEquals(fixture, withUnknownField)

        val loaded: List<Proposition> = diceFileJsonMapper().readValue(fixture)
        assertEquals("legacy-proposition", loaded.single().id)
        val failure = assertThrows(UnrecognizedPropertyException::class.java) {
            diceFileJsonMapper().readValue<List<Proposition>>(withUnknownField)
        }
        assertTrue(failure.message.orEmpty().contains("checksumV2"), failure.message)
    }

    @Test
    fun `E18 the file mapper keeps the process read limits and raises only the nesting depth`() {
        val saved = StreamReadConstraints.defaults()
        try {
            // A raised limit, so another test building a mapper meanwhile cannot fail because of it.
            StreamReadConstraints.overrideDefaultStreamReadConstraints(saved.rebuild().maxNumberLength(2000).build())
            val fileMapper = diceFileJsonMapper()

            val digits = "1".repeat(1500)
            val read: Map<String, Any> = fileMapper.readValue("""{"n":$digits}""")
            assertEquals(BigInteger(digits), read["n"])

            var deep: Any = emptyList<Any>()
            repeat(509) { deep = listOf(deep) }
            val deepJson = jacksonObjectMapper().writeValueAsString(deep)
            assertEquals(510, deepJson.takeWhile { it == '[' }.length)
            fileMapper.readTree(deepJson)
        } finally {
            StreamReadConstraints.overrideDefaultStreamReadConstraints(saved)
        }
    }
}
