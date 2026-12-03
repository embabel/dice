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

import com.embabel.agent.core.ContextId
import com.embabel.dice.proposition.Proposition
import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.BigIntegerNode
import com.fasterxml.jackson.databind.node.BinaryNode
import com.fasterxml.jackson.databind.node.DecimalNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.MissingNode
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer
import com.fasterxml.jackson.databind.util.RawValue
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tools.jackson.core.JacksonException
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Duration
import java.time.Instant
import java.time.Month
import java.util.Locale
import com.fasterxml.jackson.databind.annotation.JsonSerialize as Jackson2JsonSerialize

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
    fun `E9 a Jackson 2 tree value in proposition metadata writes the same JSON Jackson 2 wrote`() {
        val nodes = JsonNodeFactory.instance
        val node = nodes.objectNode()
        node.put("key", "value")
        node.set<JsonNode>("n", nodes.arrayNode().add(1).add(2.5).addNull())
        node.put("s", "smile 😀")
        node.set<JsonNode>("d", DecimalNode(BigDecimal("0.1234567890123456789012345678900")))
        node.set<JsonNode>("big", BigIntegerNode(BigInteger.TWO.pow(70)))
        node.set<JsonNode>("bin", BinaryNode(byteArrayOf(1, 2, 3)))
        node.set<JsonNode>("missing", MissingNode.getInstance())
        node.putRawValue("raw", RawValue("{\"x\":1}"))

        var deep: JsonNode = node
        repeat(600) { deep = nodes.arrayNode().add(deep) }

        val metadataCases = listOf(
            mapOf("m" to node),
            mapOf("list" to listOf(node, mapOf("inner" to node))),
            mapOf("deep" to deep),
        )
        for (metadata in metadataCases) {
            val text = assertMetadataWrittenAsJackson2Did(propositionWith(metadata))

            assertTrue(text.contains("0.1234567890123456789012345678900"), text.take(300))
            assertTrue(text.contains("1180591620717411303424"), text.take(300))
            assertTrue(text.contains("\"raw\":{\"x\":1}"), text.take(300))
        }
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
    fun `E12 a Jackson 2 missing node in proposition metadata writes as null, as Jackson 2 wrote it`() {
        val nodes = JsonNodeFactory.instance
        val missing = nodes.objectNode().path("absent")
        val metadata = linkedMapOf(
            "missing" to missing,
            "list" to listOf(missing, "after"),
            "obj" to nodes.objectNode().also { it.set<JsonNode>("a", missing); it.put("b", 1) },
            "arr" to nodes.arrayNode().add(missing).add("after"),
        )

        val text = assertMetadataWrittenAsJackson2Did(propositionWith(metadata))

        assertTrue(
            text.contains("\"metadata\":{\"missing\":null,\"list\":[null,\"after\"],\"obj\":{\"a\":null,\"b\":1},\"arr\":[null,\"after\"]}"),
            text,
        )
    }

    @Test
    fun `E13 a metadata value keeps the Jackson 2 serializer its class names and never writes its getters`() {
        val text = assertMetadataWrittenAsJackson2Did(propositionWith(mapOf("host" to PublicLabel())))

        assertTrue(text.contains("\"metadata\":{\"host\":\"public-label\"}"), text)
        assertFalse(text.contains("internalValue"), text)
        assertFalse(text.contains("private-value"), text)
    }

    @Test
    fun `E14 a month, a locale and an exact decimal in metadata keep their Jackson 2 encoding`() {
        val values = listOf(Month.FEBRUARY, Locale.US, BigDecimal("0.1234567890123456789012345678900"))

        val text = assertMetadataWrittenAsJackson2Did(propositionWith(mapOf("values" to values)))

        assertTrue(
            text.contains("\"metadata\":{\"values\":[\"FEBRUARY\",\"en_US\",0.1234567890123456789012345678900]}"),
            text,
        )
    }

    @Test
    fun `E15 a metadata value Jackson 2 cannot write fails the file mapper's write with the cause attached`() {
        val failure = assertThrows(JacksonException::class.java) {
            diceFileJsonMapper().writeValueAsString(propositionWith(mapOf("bad" to Any())))
        }

        assertTrue(
            generateSequence(failure as Throwable) { it.cause }
                .any { it is JsonProcessingException },
            failure.toString(),
        )
    }

    @Test
    fun `E16 proposition metadata keeps the number text Jackson 2 wrote`() {
        val numbers = listOf(
            1.0E10,
            1.0E-5,
            1.5f,
            -0.0,
            Double.MAX_VALUE,
            BigDecimal("1E+3"),
            BigDecimal("0.1234567890123456789012345678900"),
            BigInteger.TWO.pow(70),
            Long.MIN_VALUE,
        )

        val metadataCases = listOf(
            mapOf("numbers" to numbers),
            mapOf("outer" to mapOf("inner" to numbers, "e" to 1.0E10, "small" to 1.0E-5)),
        )
        for (metadata in metadataCases) {
            val text = assertMetadataWrittenAsJackson2Did(propositionWith(metadata))

            assertTrue(text.contains("1.0E10"), text)
            assertTrue(text.contains("1.0E-5"), text)
        }
    }

    /** Writes in Jackson 2 only through its toString, so its getter must never reach the output. */
    @Jackson2JsonSerialize(using = ToStringSerializer::class)
    class PublicLabel {
        @Suppress("unused") // Read by any writer that ignores the class's own serializer.
        val internalValue: String get() = "private-value"

        override fun toString() = "public-label"
    }

    private fun propositionWith(metadata: Map<String, Any>): Proposition =
        Proposition(
            id = "p",
            contextId = ContextId("c"),
            text = "t",
            mentions = emptyList(),
            confidence = 0.9,
            created = Instant.EPOCH,
            contentRevised = Instant.EPOCH,
            metadataRevised = Instant.EPOCH,
            metadata = metadata,
        )

    /**
     * Writes a proposition with the file mapper and checks its metadata is exactly what the
     * Jackson 2 store wrote, as text and as UTF-8 bytes.
     *
     * @param p the proposition to write
     * @return the file mapper's text for the proposition
     */
    private fun assertMetadataWrittenAsJackson2Did(p: Proposition): String {
        val legacy = jacksonObjectMapper().findAndRegisterModules()
        val text = diceFileJsonMapper().writeValueAsString(p)
        val bytesText = String(diceFileJsonMapper().writeValueAsBytes(p), Charsets.UTF_8)

        val expected = "\"metadata\":" + legacy.writeValueAsString(p.metadata)
        assertTrue(text.contains(expected), "expected $expected in $text")
        val expectedBytes = "\"metadata\":" + String(legacy.writeValueAsBytes(p.metadata), Charsets.UTF_8)
        assertTrue(bytesText.contains(expectedBytes), "expected $expectedBytes in $bytesText")
        return text
    }
}
