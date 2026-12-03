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
package com.embabel.dice.proposition.store

import com.embabel.agent.core.ContextId
import com.embabel.common.core.types.TextSimilaritySearchRequest
import com.embabel.dice.proposition.EntityMention
import com.embabel.dice.proposition.MentionRole
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.provenance.ConnectorRef
import com.embabel.dice.provenance.ContentAddressedLocator
import com.embabel.dice.provenance.FileLocator
import com.embabel.dice.provenance.ProvenanceEntry
import com.embabel.dice.provenance.SourceRevisionRef
import com.embabel.dice.provenance.UriLocator
import com.embabel.dice.store.ContextReadScope
import com.embabel.dice.store.ReadBudget
import com.embabel.dice.store.ReadCriteria
import com.embabel.dice.store.ScopedReadSpec
import com.embabel.dice.temporal.TemporalMetadata
import com.fasterxml.jackson.annotation.JsonIdentityInfo
import com.fasterxml.jackson.annotation.ObjectIdGenerators
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.databind.node.BigIntegerNode
import com.fasterxml.jackson.databind.node.BinaryNode
import com.fasterxml.jackson.databind.node.DecimalNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.MissingNode
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer
import com.fasterxml.jackson.databind.util.RawValue
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import tools.jackson.core.JacksonException
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.Month
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import com.fasterxml.jackson.databind.annotation.JsonSerialize as Jackson2JsonSerialize

class JsonFilePropositionRepositoryTest {

    private val contextA = ContextId("user-a")
    private val contextB = ContextId("user-b")

    private fun proposition(
        contextId: ContextId,
        text: String,
        provenanceEntries: List<ProvenanceEntry> = emptyList(),
    ): Proposition =
        Proposition(
            contextId = contextId,
            text = text,
            mentions = emptyList(),
            confidence = 0.9,
            provenanceEntries = provenanceEntries,
        )

    @Test
    fun `scoped reads wait for a JSON save to commit or roll back`(@TempDir tempDir: Path) {
        val repository = JsonFilePropositionRepository(tempDir.resolve("propositions.json"))
        val reads = repository.scopedReads()
        val spec = ScopedReadSpec.of(ContextReadScope.ofValues(contextA.value))
        val serializing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val reading = CountDownLatch(1)
        val rejected = proposition(contextA, "temporary uncommitted fact").withMetadataValue(
            "failingValue", FailingJsonValue(serializing, release),
        )

        Executors.newFixedThreadPool(2).use { executor ->
            val write = executor.submit<Proposition> { repository.save(rejected) }
            try {
                assertTrue(serializing.await(5, TimeUnit.SECONDS))
                val read = executor.submit<Int> {
                    reading.countDown()
                    reads.count(spec, ReadCriteria.empty(), ReadBudget.ofRows(1))
                }
                assertTrue(reading.await(5, TimeUnit.SECONDS))
                assertThrows<TimeoutException> { read.get(200, TimeUnit.MILLISECONDS) }
                release.countDown()
                assertThrows<ExecutionException> { write.get(5, TimeUnit.SECONDS) }
                assertEquals(0, read.get(5, TimeUnit.SECONDS))
            } finally {
                release.countDown()
            }
        }
    }

    private class FailingJsonValue(
        private val serializing: CountDownLatch,
        private val release: CountDownLatch,
    ) {
        @Suppress("unused") // Jackson reads this property when writing the pending file.
        val value: Int
            get() {
                serializing.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                error("Fail after the store has published its pending state")
            }
    }

    @Test
    fun `propositions saved by one instance are recovered by a fresh instance over the same file`(
        @TempDir tempDir: Path,
    ) {
        val storeFile = tempDir.resolve("propositions.json")

        val first = proposition(contextA, "first statement")
        val second = proposition(contextB, "second statement")

        // Process 1: persist two propositions in different contexts.
        JsonFilePropositionRepository(storeFile).apply {
            save(first)
            save(second)
        }

        // Process restart: a brand-new instance over the same file must recover state.
        val reloaded = JsonFilePropositionRepository(storeFile)

        assertEquals(2, reloaded.count())
        assertEquals(first, reloaded.findById(first.id))

        val forA = reloaded.findByContextIdValue(contextA.value)
        assertEquals(1, forA.size)
        assertEquals(first, forA.single())
    }

    @Test
    fun `constructed without an embedding service findSimilarWithScores degrades to empty`(
        @TempDir tempDir: Path,
    ) {
        val repo = JsonFilePropositionRepository(tempDir.resolve("propositions.json"))
        repo.save(proposition(contextA, "first statement"))

        val results = repo.findSimilarWithScores(
            TextSimilaritySearchRequest(query = "first", topK = 10, similarityThreshold = 0.0),
        )

        assertTrue(results.isEmpty())
    }

    @Test
    fun `portable source queries retain their meanings across a JSON reload`(
        @TempDir tempDir: Path,
    ) {
        val storeFile = tempDir.resolve("propositions.json")
        val fixture = PortableSourceQueryFixture()
        val repository = JsonFilePropositionRepository(storeFile)
        repository.saveAll(fixture.propositions)

        assertPortableSourceQueries(repository, fixture)
        assertPortableSourceQueries(JsonFilePropositionRepository(storeFile), fixture)
    }

    @Test
    fun `legacy JSON without source revision participates only as revisionless evidence`(
        @TempDir tempDir: Path,
    ) {
        val storeFile = tempDir.resolve("propositions.json")
        val locator = UriLocator("https://example.com/legacy-source")
        val local = proposition(
            contextA,
            "legacy local",
            listOf(ProvenanceEntry(locator = locator, sourceRevision = "legacy-r1")),
        )
        val foreign = proposition(
            contextB,
            "legacy foreign",
            listOf(ProvenanceEntry(locator = locator, sourceRevision = "legacy-r1")),
        )
        JsonFilePropositionRepository(storeFile).saveAll(listOf(local, foreign))

        val currentJson = Files.readString(storeFile)
        val oldJson = currentJson.replace(
            Regex(",\\s*\"sourceRevision\"\\s*:\\s*(?:null|\"(?:\\\\.|[^\"\\\\])*\")"),
            "",
        )
        assertTrue(oldJson != currentJson)
        assertTrue(!oldJson.contains("\"sourceRevision\""))
        Files.writeString(storeFile, oldJson)

        val reloaded = JsonFilePropositionRepository(storeFile)
        val allSourceVersions = reloaded.findBySourceKey(contextA, locator.key())
        val exactRevision = reloaded.findBySourceRevision(
            contextA,
            SourceRevisionRef(locator.key(), "legacy-r1"),
        )
        val revisionless = reloaded.findRevisionlessBySourceLocator(contextA, locator)

        assertEquals(listOf(local.id), allSourceVersions.map { it.id })
        assertEquals(emptyList<Proposition>(), exactRevision)
        assertEquals(listOf(local.id), revisionless.map { it.id })
        assertEquals(false, allSourceVersions.any { it.id == foreign.id })
        assertEquals(false, revisionless.any { it.id == foreign.id })
    }

    private fun legacyFixtureBytes(): ByteArray =
        checkNotNull(javaClass.getResourceAsStream("/compat/propositions-jackson2.json")) {
            "missing compat fixture"
        }.use { it.readAllBytes() }

    private fun copyOfLegacyFixture(tempDir: Path): Path =
        tempDir.resolve("propositions.json").also { Files.write(it, legacyFixtureBytes()) }

    @Test
    fun `E1 a file written by the Jackson 2 store opens with every field intact`(@TempDir tempDir: Path) {
        val repository = JsonFilePropositionRepository(copyOfLegacyFixture(tempDir))

        assertEquals(1, repository.count())
        val loaded = checkNotNull(repository.findById("legacy-proposition"))
        assertEquals(Instant.parse("2026-01-02T03:04:05.123456789Z"), loaded.created)
        assertEquals(Instant.parse("2026-01-01T00:00:00.5Z"), loaded.temporal!!.observedAt)
        assertEquals(listOf("older-proposition"), loaded.temporal!!.supersedes)
        assertEquals(UriLocator("https://example.com/source"), loaded.provenanceEntries.single().locator)
        assertTrue(loaded.text.endsWith("\uD83D\uDE00"))
        assertEquals(MentionRole.SUBJECT, loaded.mentions.single().role)
    }

    @Test
    fun `E2 re-saving a Jackson 2 file unchanged writes what Jackson 2 would write`(@TempDir tempDir: Path) {
        val storeFile = copyOfLegacyFixture(tempDir)
        val repository = JsonFilePropositionRepository(storeFile)
        val loaded = checkNotNull(repository.findById("legacy-proposition"))

        repository.save(loaded)
        val saved = Files.readAllBytes(storeFile)

        // The two getter-only properties can swap places from one JVM to the next, on Jackson 2
        // and 3 alike, so the fixture is compared as a tree and the exact bytes against Jackson 2
        // running in this same JVM.
        val treeReader = JsonMapper.builder().build()
        assertEquals(treeReader.readTree(legacyFixtureBytes()), treeReader.readTree(saved))
        val jackson2Bytes = jacksonObjectMapper().findAndRegisterModules().writeValueAsBytes(listOf(loaded))
        assertArrayEquals(jackson2Bytes, saved)
    }

    @Test
    fun `E3 a proposition with temporal metadata reopens equal`(@TempDir tempDir: Path) {
        val storeFile = tempDir.resolve("propositions.json")
        val saved = proposition(contextA, "valid for a while").copy(
            temporal = TemporalMetadata(
                observedAt = Instant.parse("2026-01-01T00:00:00.5Z"),
                validFrom = Instant.parse("2026-01-01T00:00:00Z"),
                validTo = Instant.parse("2027-01-01T00:00:00.000000001Z"),
                supersedes = listOf("older-proposition"),
                contradicts = listOf("rival-proposition"),
            ),
        )
        JsonFilePropositionRepository(storeFile).save(saved)

        assertEquals(saved, JsonFilePropositionRepository(storeFile).findById(saved.id))
    }

    @Test
    fun `E4 a Jackson 2 file with null map values and null list entries still opens`(@TempDir tempDir: Path) {
        val storeFile = copyOfLegacyFixture(tempDir)
        val original = Files.readString(storeFile)
        val withNulls = original
            .replace("\"metadata\":{\"origin\":\"fixture\"}", "\"metadata\":{\"origin\":null}")
            .replace("\"sourceIds\":[]", "\"sourceIds\":[null]")
        assertTrue(withNulls.contains("\"metadata\":{\"origin\":null}"))
        assertTrue(withNulls.contains("\"sourceIds\":[null]"))
        Files.writeString(storeFile, withNulls)

        val repository = JsonFilePropositionRepository(storeFile)

        assertEquals(1, repository.count())
        assertEquals("legacy-proposition", repository.findAll().single().id)
    }

    @Test
    fun `F1 a Jackson 2 tree value in metadata survives a save and reopen`(@TempDir tempDir: Path) {
        val storeFile = tempDir.resolve("propositions.json")
        val node = JsonNodeFactory.instance.objectNode().apply {
            put("key", "value")
            putArray("n").add(1).add(2.5)
            set<JsonNode>("d", DecimalNode(BigDecimal("0.1234567890123456789012345678900")))
        }
        val saved = proposition(contextA, "carries a Jackson 2 tree")
            .withMetadataValue("node", node)
            .withMetadataValue("list", listOf(node))
        JsonFilePropositionRepository(storeFile).save(saved)

        // Untyped metadata reads a fraction back as a Double, so precision is checked in the file text.
        assertTrue(Files.readString(storeFile).contains("0.1234567890123456789012345678900"))
        val reloaded = checkNotNull(JsonFilePropositionRepository(storeFile).findById(saved.id))
        val reloadedNode = reloaded.metadata["node"] as Map<*, *>
        assertEquals("value", reloadedNode["key"])
        assertEquals(listOf(1, 2.5), reloadedNode["n"])
        val reloadedList = reloaded.metadata["list"] as List<*>
        assertEquals(1, reloadedList.size)
        assertEquals("value", (reloadedList.single() as Map<*, *>)["key"])
    }

    @Test
    fun `F2 a metadata value that cannot be written fails the save and changes nothing`(@TempDir tempDir: Path) {
        val storeFile = tempDir.resolve("propositions.json")
        val repository = JsonFilePropositionRepository(storeFile)
        repository.save(proposition(contextA, "written first"))
        val bytesAfterFirstSave = Files.readAllBytes(storeFile)
        val unwritable = proposition(contextA, "holds an empty bean").withMetadataValue("bad", Any())

        assertThrows<Exception> { repository.save(unwritable) }

        assertArrayEquals(bytesAfterFirstSave, Files.readAllBytes(storeFile))
        assertNull(repository.findById(unwritable.id))
    }

    @Test
    fun `F3 a Jackson 2 file with metadata nested 510 deep reopens`(@TempDir tempDir: Path) {
        val storeFile = tempDir.resolve("propositions.json")
        var deep: Any = emptyList<Any>()
        repeat(509) { deep = listOf(deep) }
        val p = proposition(contextA, "deeply nested metadata").withMetadataValue("deep", deep)
        jacksonObjectMapper().findAndRegisterModules().writeValue(storeFile.toFile(), listOf(p))

        val repository = JsonFilePropositionRepository(storeFile)

        assertEquals(p.id, repository.findById(p.id)?.id)
    }

    @Test
    fun `F4 a file whose provenance entry carries an unknown field refuses to open and stays unchanged`(
        @TempDir tempDir: Path,
    ) {
        val storeFile = tempDir.resolve("propositions.json")
        val fixture = String(legacyFixtureBytes(), Charsets.UTF_8)
        val withUnknownField = fixture.replace("\"contentHash\":null", "\"checksumV2\":1,\"contentHash\":null")
        assertNotEquals(fixture, withUnknownField)
        Files.writeString(storeFile, withUnknownField)
        val before = Files.readAllBytes(storeFile)

        val failure = assertThrows<JacksonException> { JsonFilePropositionRepository(storeFile) }

        assertTrue(failure.message.orEmpty().contains("checksumV2"), failure.message)
        assertArrayEquals(before, Files.readAllBytes(storeFile))
    }

    /** Writes in Jackson 2 only through its toString, so its getter must never reach the file. */
    @Jackson2JsonSerialize(using = ToStringSerializer::class)
    class PublicLabel {
        @Suppress("unused") // Read by any writer that ignores the class's own serializer.
        val internalValue: String get() = "synthetic-internal-field"

        override fun toString() = "public-label"
    }

    /** Jackson writes this object in full the first time and as its integer id after that. */
    @JsonIdentityInfo(generator = ObjectIdGenerators.IntSequenceGenerator::class, property = "oid")
    class SharedValue(val name: String)

    @Test
    fun `G1 a mention hint keeps the Jackson 2 serializer its class names`(@TempDir tempDir: Path) {
        val storeFile = tempDir.resolve("propositions.json")
        val mention = EntityMention("Alice", "Person", null, MentionRole.SUBJECT, mapOf("hint" to PublicLabel()))
        val saved = Proposition(contextId = contextA, text = "Alice reads", mentions = listOf(mention), confidence = 0.9)
        JsonFilePropositionRepository(storeFile).save(saved)

        val text = Files.readString(storeFile)
        assertTrue(text.contains("\"hint\":\"public-label\""), text)
        assertFalse(text.contains("synthetic-internal-field"), text)
        val reloaded = checkNotNull(JsonFilePropositionRepository(storeFile).findById(saved.id))
        assertEquals("public-label", reloaded.mentions.single().hints["hint"])
    }

    @Test
    fun `G2 an object shared by two propositions' metadata is written once and then by its id`(
        @TempDir tempDir: Path,
    ) {
        val storeFile = tempDir.resolve("propositions.json")
        val shared = SharedValue("shared")
        val first = proposition(contextA, "first holder").withMetadataValue("shared", shared)
        val second = proposition(contextA, "second holder").withMetadataValue("shared", shared)
        JsonFilePropositionRepository(storeFile).saveAll(listOf(first, second))

        val text = Files.readString(storeFile)
        assertEquals(1, Regex("\"name\":\"shared\"").findAll(text).count(), text)
        // The store's map decides which proposition comes first, so either one may hold the full object.
        val reloaded = JsonFilePropositionRepository(storeFile)
        val values = listOf(first.id, second.id).map { checkNotNull(reloaded.findById(it)).metadata["shared"] }
        val full = values.filterIsInstance<Map<*, *>>().single()
        assertEquals("shared", full["name"])
        val reference = values.single { it !is Map<*, *> }
        assertTrue(reference is Int, "expected an integer id, got $reference")
        assertEquals(full["oid"], reference)
    }

    @Test
    fun `G3 proposition metadata is written byte for byte as the Jackson 2 store wrote it`(@TempDir tempDir: Path) {
        val storeFile = tempDir.resolve("propositions.json")
        val nodes = JsonNodeFactory.instance
        val node = nodes.objectNode().apply {
            put("key", "value")
            set<JsonNode>("n", nodes.arrayNode().add(1).add(2.5).addNull())
            put("s", "smile \uD83D\uDE00")
            set<JsonNode>("d", DecimalNode(BigDecimal("0.1234567890123456789012345678900")))
            set<JsonNode>("big", BigIntegerNode(BigInteger.TWO.pow(70)))
            set<JsonNode>("bin", BinaryNode(byteArrayOf(1, 2, 3)))
            set<JsonNode>("missing", MissingNode.getInstance())
            putRawValue("raw", RawValue("{\"x\":1}"))
        }
        val numbers = listOf(1.0E10, 1.0E-5, -0.0, Double.MAX_VALUE, BigDecimal("1E+3"), Long.MIN_VALUE)
        val p = proposition(contextA, "carries Jackson 2 values")
            .withMetadataValue("node", node)
            .withMetadataValue("host", PublicLabel())
            .withMetadataValue("month", Month.FEBRUARY)
            .withMetadataValue("locale", Locale.US)
            .withMetadataValue("numbers", numbers)
        JsonFilePropositionRepository(storeFile).save(p)

        val legacy = jacksonObjectMapper().findAndRegisterModules()
        val bytes = Files.readAllBytes(storeFile)
        assertArrayEquals(legacy.writeValueAsBytes(listOf(p)), bytes)
        val text = String(bytes, Charsets.UTF_8)
        for (expected in listOf(
            "0.1234567890123456789012345678900",
            "1180591620717411303424",
            "\"raw\":{\"x\":1}",
            "\"public-label\"",
            "\"FEBRUARY\"",
            "\"en_US\"",
            "1.0E10",
        )) {
            assertTrue(text.contains(expected), "expected $expected in $text")
        }
        assertFalse(text.contains("internalValue"), text)
        val reloaded = checkNotNull(JsonFilePropositionRepository(storeFile).findById(p.id))
        assertEquals("public-label", reloaded.metadata["host"])
        assertEquals("FEBRUARY", reloaded.metadata["month"])
        assertEquals("en_US", reloaded.metadata["locale"])
        assertEquals(mapOf("x" to 1), (reloaded.metadata["node"] as Map<*, *>)["raw"])
    }

    @Test
    fun `F6 a proposition with every nested record populated reopens equal under strict reading`(
        @TempDir tempDir: Path,
    ) {
        val storeFile = tempDir.resolve("propositions.json")
        val saved = Proposition(
            contextId = contextA,
            text = "Acme hired Bob",
            mentions = listOf(
                EntityMention("Acme", "Company", "acme-1", MentionRole.SUBJECT, mapOf("note" to "café")),
                EntityMention("Bob", "Person", "bob-1", MentionRole.OBJECT),
            ),
            confidence = 0.8,
            reasoning = "stated in the source",
            grounding = listOf("chunk-1"),
            sourceIds = listOf("source-1"),
            uri = "https://example.com/p",
            temporal = TemporalMetadata(
                observedAt = Instant.parse("2026-01-01T00:00:00.5Z"),
                validFrom = Instant.parse("2026-01-01T00:00:00Z"),
                validTo = Instant.parse("2027-01-01T00:00:00Z"),
                invalidatedAt = Instant.parse("2026-06-01T00:00:00Z"),
                supersedes = listOf("older-proposition"),
                contradicts = listOf("rival-proposition"),
            ),
            provenanceEntries = listOf(
                ProvenanceEntry(UriLocator("https://example.com/source", "Source"), "chunk-1", 0, 10, "hash-1", "r1"),
                ProvenanceEntry(FileLocator("/tmp/notes.md", "Notes"), sourceRevision = "r2"),
                ProvenanceEntry(ContentAddressedLocator("sha256:abc", "Blob"), sourceRevision = "r3"),
                ProvenanceEntry(ConnectorRef("drive", "doc-1", "Doc"), sourceRevision = "r4"),
            ),
        ).withMetadataValue("origin", "test")
        JsonFilePropositionRepository(storeFile).save(saved)

        assertEquals(saved, JsonFilePropositionRepository(storeFile).findById(saved.id))
    }

    @Test
    fun `H1 a file Jackson 2 wrote with millisecond timestamps reopens with the same instants`(@TempDir tempDir: Path) {
        val storeFile = tempDir.resolve("propositions.json")
        val p = timestamped(
            created = Instant.parse("2026-01-02T03:04:05.123Z"),
            contentRevised = Instant.parse("2026-01-02T03:04:05Z"),
            metadataRevised = Instant.parse("1969-12-31T23:59:58.123Z"),
            observedAt = Instant.parse("2026-01-01T00:00:00.5Z"),
        )
        jacksonObjectMapper().findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATE_TIMESTAMPS_AS_NANOSECONDS)
            .writeValue(storeFile.toFile(), listOf(p))

        val text = Files.readString(storeFile)
        for (expected in listOf(
            "\"created\":1767323045123",
            "\"contentRevised\":1767323045000",
            "\"metadataRevised\":-1877",
            "\"observedAt\":1767225600500",
        )) {
            assertTrue(text.contains(expected), "expected $expected in $text")
        }
        assertFalse(text.contains("1767323045."), text)

        val reloaded = checkNotNull(JsonFilePropositionRepository(storeFile).findById(p.id))
        assertEquals(storedInstants(p), storedInstants(reloaded))
    }

    @Test
    fun `H2 a file the stock Jackson 2 writer wrote keeps reading decimal seconds exactly`(@TempDir tempDir: Path) {
        val storeFile = tempDir.resolve("propositions.json")
        val p = timestamped(
            created = Instant.parse("2026-01-02T03:04:05Z"),
            contentRevised = Instant.EPOCH,
            metadataRevised = Instant.parse("1969-12-31T23:59:58.123456789Z"),
            observedAt = Instant.parse("2026-01-02T03:04:05.123456789Z"),
        )
        jacksonObjectMapper().findAndRegisterModules().writeValue(storeFile.toFile(), listOf(p))

        val text = Files.readString(storeFile)
        for (expected in listOf(
            "\"created\":1767323045.000000000",
            "\"contentRevised\":0.0",
            "\"metadataRevised\":-1.876543211",
            "\"observedAt\":1767323045.123456789",
        )) {
            assertTrue(text.contains(expected), "expected $expected in $text")
        }

        val reloaded = checkNotNull(JsonFilePropositionRepository(storeFile).findById(p.id))
        assertEquals(storedInstants(p), storedInstants(reloaded))
    }

    /**
     * Builds a proposition with the given timestamps. It was last accessed when its content was revised.
     *
     * @param created when the proposition was created
     * @param contentRevised when its content last changed
     * @param metadataRevised when its metadata last changed
     * @param observedAt when the fact was observed
     * @return the proposition
     */
    private fun timestamped(
        created: Instant,
        contentRevised: Instant,
        metadataRevised: Instant,
        observedAt: Instant,
    ): Proposition = Proposition(
        contextId = contextA,
        text = "a fact with fixed timestamps",
        mentions = emptyList(),
        confidence = 0.9,
        created = created,
        contentRevised = contentRevised,
        metadataRevised = metadataRevised,
        temporal = TemporalMetadata(observedAt = observedAt),
    )

    /**
     * Lists every instant a stored proposition carries, in a fixed order.
     *
     * @param p the proposition
     * @return its created, revision, access and observation instants
     */
    private fun storedInstants(p: Proposition): List<Instant?> =
        listOf(p.created, p.contentRevised, p.metadataRevised, p.lastAccessed, p.temporal?.observedAt)
}
