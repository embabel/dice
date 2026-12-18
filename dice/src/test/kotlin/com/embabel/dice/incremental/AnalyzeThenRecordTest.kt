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
package com.embabel.dice.incremental

import com.embabel.agent.core.ContextId
import com.embabel.agent.core.DataDictionary
import com.embabel.agent.rag.model.Chunk
import com.embabel.dice.common.SourceAnalysisContext
import com.embabel.dice.common.resolver.AlwaysCreateEntityResolver
import com.embabel.dice.common.support.Sha256ContentHasher
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

/*
 * Contract for AbstractIncrementalAnalyzer.analyzeThenRecord and the analyze behaviour it shares.
 *
 * R1  The source must have at least triggerInterval new items past the bookmark to be analysed.
 * R2  The batch must not already be recorded to be analysed. The recorded hash covers the batch's
 *     chunk id and the window text, so it never matches a hash of text alone, and two sources whose
 *     ids only UTF-8 would confuse are both analysed.
 * E1  When the window is ready and new, the result of processChunk is returned.
 * E2  The result is handed to the store before anything is recorded.
 * E3  If the store throws, nothing is recorded, onProcessed is not called, and the exception
 *     propagates.
 * E4  If the store returns, the bookmark and the hash are recorded, then onProcessed runs.
 * E5  When the window is not ready or already processed, null is returned and neither
 *     processChunk nor the store runs.
 * I1  analyze keeps its trigger rule and still records before it returns.
 * L1  After a successful call, a second call on the same unchanged source returns null.
 * J1  analyzeThenRecord is synthetic in bytecode, so Java source cannot call it.
 * C1  A window analysed again after a failed store gets the same chunk id as the first attempt.
 * C2  The chunk id is a UUID that depends only on the context, the source id and where the batch
 *     of new items starts, so a fresh analyzer and history store give the same id.
 * C3  Windows that differ in context, source id or batch start get different chunk ids, including
 *     strings the UTF-8 encoder would map to the same bytes. Different text from the same batch
 *     start keeps the id.
 * C4  The chunk id for a known window is pinned, so a change to how it is derived fails a test.
 * W1  analyzeNow with no new items past the bookmark returns null and runs nothing.
 * W2  A window never reads more than windowSize items, earlier items included, even when
 *     overlapSize leaves no room for new ones.
 * B1  A batch is triggerInterval new items, capped at windowSize. The earlier items give way when
 *     the window is full, so a first batch that fills the window is read whole.
 * B2  With triggerInterval 0 a batch is everything waiting, up to windowSize items.
 * B3  The earlier items fill the room the batch actually read leaves, so a short batch (trigger 0,
 *     or analyzeNow with fewer items waiting than the trigger) still shows earlier items.
 * B4  The largest allowed windowSize does not overflow when working out where a batch ends.
 * F1  A formatter that changes the list it is given cannot move items between the earlier text
 *     and the new text.
 */
class AnalyzeThenRecordTest {

    private val contextId = ContextId("analyze-then-record")
    private val context = SourceAnalysisContext(
        schema = DataDictionary.fromClasses("analyze-then-record"),
        entityResolver = AlwaysCreateEntityResolver,
        contextId = contextId,
    )

    private class ListSource(
        override val id: String,
        val items: MutableList<String>,
    ) : IncrementalSource<String> {
        override val size: Int get() = items.size
        override fun getItems(start: Int, end: Int): List<String> = items.subList(start, end).toList()
    }

    /**
     * Records every call so the tests can check order and counts. The result is "result-N"
     * where N counts processChunk calls.
     */
    private class RecordingAnalyzer(
        store: ChunkHistoryStore,
        config: WindowConfig = WindowConfig(),
        formatter: IncrementalSourceFormatter<String> = object : IncrementalSourceFormatter<String> {
            override fun format(items: List<String>): String = items.joinToString("\n")
        },
    ) : AbstractIncrementalAnalyzer<String, String>(
        historyStore = store,
        formatter = formatter,
        config = config,
    ) {
        val chunks = mutableListOf<Chunk>()
        val events = mutableListOf<String>()

        override fun processChunk(chunk: Chunk, context: SourceAnalysisContext): String {
            chunks += chunk
            return "result-${chunks.size}"
        }

        override fun onProcessed(
            source: IncrementalSource<String>,
            startIndex: Int,
            endIndex: Int,
            result: String,
        ) {
            events += "onProcessed:$result"
        }

        fun run(
            source: IncrementalSource<String>,
            context: SourceAnalysisContext,
            store: (String) -> Unit,
        ): String? = analyzeThenRecord(source, context, store)
    }

    /**
     * The history key the analyzer records for one batch: the batch's chunk id, a newline, then the
     * window text. Spelled out here so a change to the format fails a test.
     */
    private fun hashOf(chunkId: String, text: String): HashKey =
        HashKey(contextId, Sha256ContentHasher.hash(chunkId + "\n" + text))

    private val fourItems = listOf("a", "b", "c", "d")
    private val fourItemText = fourItems.joinToString("\n")

    // R1, E5: too few new items -> null, no processChunk, no store call.
    @Test
    fun `R1 E5 fewer new items than triggerInterval returns null and runs nothing`() {
        val store = InMemoryChunkHistoryStore()
        val analyzer = RecordingAnalyzer(store)
        val source = ListSource("src", mutableListOf("a", "b", "c"))
        var storeCalls = 0

        val result = analyzer.run(source, context) { storeCalls++ }

        assertNull(result)
        assertEquals(0, analyzer.chunks.size)
        assertEquals(0, storeCalls)
        assertNull(store.getLastBookmark(BookmarkKey(contextId, "src")))
    }

    // R1 boundary: exactly triggerInterval new items is enough.
    @Test
    fun `R1 exactly triggerInterval new items is enough to analyse`() {
        val analyzer = RecordingAnalyzer(InMemoryChunkHistoryStore())
        val source = ListSource("src", fourItems.toMutableList())

        val result = analyzer.run(source, context) { }

        assertNotNull(result)
        assertEquals(1, analyzer.chunks.size)
    }

    // E3: store throws -> exception propagates, nothing recorded, onProcessed not called.
    // The next call analyses the window again.
    @Test
    fun `E3 store throwing propagates the exception and records nothing`() {
        val store = InMemoryChunkHistoryStore()
        val analyzer = RecordingAnalyzer(store)
        val source = ListSource("src", fourItems.toMutableList())

        assertThrows(IllegalStateException::class.java) {
            analyzer.run(source, context) { throw IllegalStateException("store down") }
        }

        assertNull(store.getLastBookmark(BookmarkKey(contextId, "src")))
        assertEquals(false, store.isProcessed(hashOf(analyzer.chunks.single().id, fourItemText)))
        assertEquals(emptyList<String>(), analyzer.events)
    }

    @Test
    fun `E3 a window whose store failed is analysed again on the next call`() {
        val store = InMemoryChunkHistoryStore()
        val analyzer = RecordingAnalyzer(store)
        val source = ListSource("src", fourItems.toMutableList())

        assertThrows(IllegalStateException::class.java) {
            analyzer.run(source, context) { throw IllegalStateException("store down") }
        }
        val retry = analyzer.run(source, context) { }

        assertEquals("result-2", retry)
        assertEquals(2, analyzer.chunks.size)
        assertEquals(4, store.getLastBookmark(BookmarkKey(contextId, "src"))?.endIndex)
    }

    // E2, E4: the store runs before recording, and recording happens before onProcessed.
    @Test
    fun `E2 E4 store sees no bookmark yet, then bookmark and hash are recorded before onProcessed`() {
        val store = InMemoryChunkHistoryStore()
        val analyzer = RecordingAnalyzer(store)
        val source = ListSource("src", fourItems.toMutableList())
        val bookmarkSeenByStore = mutableListOf<Any?>()

        val result = analyzer.run(source, context) { stored ->
            bookmarkSeenByStore += store.getLastBookmark(BookmarkKey(contextId, "src"))
            analyzer.events += "store:$stored"
        }

        assertEquals("result-1", result)
        assertEquals(listOf<Any?>(null), bookmarkSeenByStore)
        assertEquals(listOf("store:result-1", "onProcessed:result-1"), analyzer.events)
        assertEquals(4, store.getLastBookmark(BookmarkKey(contextId, "src"))?.endIndex)
        assertEquals(true, store.isProcessed(hashOf(analyzer.chunks.single().id, fourItemText)))
    }

    // E1, L1: after success, a second call on the same source returns null and does not
    // run processChunk or the store again.
    @Test
    fun `L1 second call on an unchanged source returns null without running anything`() {
        val store = InMemoryChunkHistoryStore()
        val analyzer = RecordingAnalyzer(store)
        val source = ListSource("src", fourItems.toMutableList())
        analyzer.run(source, context) { }
        var storeCalls = 0

        val second = analyzer.run(source, context) { storeCalls++ }

        assertNull(second)
        assertEquals(1, analyzer.chunks.size)
        assertEquals(0, storeCalls)
    }

    // R2, E5: the bookmark says the window is new, but its hash was already processed, so
    // nothing runs. The bookmark is hidden here so only the hash check can stop the call.
    @Test
    fun `R2 E5 a window whose hash is already processed returns null even without a bookmark`() {
        val inner = InMemoryChunkHistoryStore()
        val store = object : ChunkHistoryStore by inner {
            override fun getLastBookmark(key: BookmarkKey): AnalysisBookmark? = null
        }
        val analyzer = RecordingAnalyzer(store)
        val source = ListSource("src", fourItems.toMutableList())
        analyzer.run(source, context) { }
        var storeCalls = 0

        val second = analyzer.run(source, context) { storeCalls++ }

        assertNull(second)
        assertEquals(1, analyzer.chunks.size)
        assertEquals(0, storeCalls)
    }

    // I1: analyze keeps its trigger rule and still records before it returns.
    @Test
    fun `I1 analyze returns null below triggerInterval and records nothing`() {
        val store = InMemoryChunkHistoryStore()
        val analyzer = RecordingAnalyzer(store)
        val source = ListSource("src", mutableListOf("a", "b", "c"))

        assertNull(analyzer.analyze(source, context))
        assertEquals(0, analyzer.chunks.size)
        assertNull(store.getLastBookmark(BookmarkKey(contextId, "src")))
    }

    @Test
    fun `I1 analyze records the window before it returns`() {
        val store = InMemoryChunkHistoryStore()
        val analyzer = RecordingAnalyzer(store)
        val source = ListSource("src", fourItems.toMutableList())

        val result = analyzer.analyze(source, context)

        assertEquals("result-1", result)
        assertEquals(4, store.getLastBookmark(BookmarkKey(contextId, "src"))?.endIndex)
        assertEquals(true, store.isProcessed(hashOf(analyzer.chunks.single().id, fourItemText)))
        assertEquals(listOf("onProcessed:result-1"), analyzer.events)
    }

    // J1: an internal function compiles to a public method with a mangled name. Marking it
    // synthetic hides it from javac.
    @Test
    fun `J1 analyzeThenRecord is synthetic so Java source cannot call it`() {
        val methods = AbstractIncrementalAnalyzer::class.java.declaredMethods
            .filter { it.name.startsWith("analyzeThenRecord") }

        assertEquals(1, methods.size)
        assertEquals(true, methods.single().isSynthetic)
    }

    /**
     * Runs one fresh analyzer with an empty history over [items] and returns the id of the chunk
     * it analysed.
     *
     * @param sourceId The id of the source to analyse.
     * @param items The items in the source.
     * @param analysisContext The context to analyse in.
     * @return The chunk id.
     */
    private fun chunkIdFor(
        sourceId: String,
        items: List<String>,
        analysisContext: SourceAnalysisContext = context,
    ): String {
        val analyzer = RecordingAnalyzer(InMemoryChunkHistoryStore())
        analyzer.run(ListSource(sourceId, items.toMutableList()), analysisContext) { }
        return analyzer.chunks.single().id
    }

    // C1: the retry reaches the store with the same chunk id, so revision sees the claims it
    // already holds as a replay instead of adding them again.
    @Test
    fun `C1 a window analysed again after a failed store keeps its chunk id`() {
        val analyzer = RecordingAnalyzer(InMemoryChunkHistoryStore())
        val source = ListSource("src", fourItems.toMutableList())

        assertThrows(IllegalStateException::class.java) {
            analyzer.run(source, context) { throw IllegalStateException("store down") }
        }
        analyzer.run(source, context) { }

        assertEquals(2, analyzer.chunks.size)
        assertEquals(analyzer.chunks[0].id, analyzer.chunks[1].id)
    }

    @Test
    fun `C2 the chunk id is a UUID that a fresh analyzer derives again`() {
        val first = chunkIdFor("src", fourItems)

        assertDoesNotThrow { UUID.fromString(first) }
        assertEquals(first, chunkIdFor("src", fourItems))
    }

    @Test
    fun `C3 windows that differ in context or source get different chunk ids, even where UTF-8 would not tell them apart`() {
        val base = chunkIdFor("src", fourItems)
        val otherContext = context.copy(contextId = ContextId("another-tenant"))

        assertNotEquals(base, chunkIdFor("src", fourItems, otherContext))
        assertNotEquals(base, chunkIdFor("other-src", fourItems))
        assertEquals(base, chunkIdFor("src", listOf("a", "b", "c", "e")), "same batch start, same id")
        assertNotEquals(chunkIdFor("src?", fourItems), chunkIdFor("src\uD800", fourItems))
    }

    @Test
    fun `C3 the same text at different bounds gets a different chunk id`() {
        val config = WindowConfig(windowSize = 4, overlapSize = 0, triggerInterval = 4)
        val fromStart = RecordingAnalyzer(InMemoryChunkHistoryStore(), config)
        fromStart.run(ListSource("src", fourItems.toMutableList()), context) { }

        val afterOne = InMemoryChunkHistoryStore()
        afterOne.recordProcessed(
            ProcessedChunkRecord(
                bookmarkKey = BookmarkKey(contextId, "src"),
                hashKey = HashKey(contextId, Sha256ContentHasher.hash("z")),
                startIndex = 0,
                endIndex = 1,
                processedAt = java.time.Instant.EPOCH,
            )
        )
        val shifted = RecordingAnalyzer(afterOne, config)
        shifted.run(ListSource("src", (listOf("z") + fourItems).toMutableList()), context) { }

        assertEquals(fromStart.chunks.single().text, shifted.chunks.single().text)
        assertNotEquals(fromStart.chunks.single().id, shifted.chunks.single().id)
    }

    @Test
    fun `C4 the chunk id of a known window is pinned`() {
        val id = UUID.fromString(chunkIdFor("src", fourItems))

        assertEquals(8, id.version())
        assertEquals(2, id.variant())
        assertEquals("0a85cfce-1a4b-88cc-8e54-0055d84099fc", id.toString())
    }

    @Test
    fun `W1 analyzeNow with no new items returns null and runs nothing`() {
        val store = InMemoryChunkHistoryStore()
        val config = WindowConfig(windowSize = 4, overlapSize = 1, triggerInterval = 1)
        val analyzer = RecordingAnalyzer(store, config)
        val source = ListSource("src", mutableListOf("Acme", "Thanks"))
        analyzer.analyze(source, context)
        analyzer.analyze(source, context)

        val forced = analyzer.analyzeNow(source, context)

        assertNull(forced, "nothing new to analyse")
        assertEquals(2, analyzer.chunks.size)
        assertEquals(2, store.getLastBookmark(BookmarkKey(contextId, "src"))?.endIndex)
    }

    @Test
    fun `W2 a window reads no more than windowSize items when the overlap fills it`() {
        val config = WindowConfig(windowSize = 2, overlapSize = 2, triggerInterval = 1)
        val analyzer = RecordingAnalyzer(InMemoryChunkHistoryStore(), config)
        val source = ListSource("src", mutableListOf("a", "b", "c", "d"))

        while (analyzer.analyze(source, context) != null) Unit

        assertEquals(4, analyzer.chunks.size, "one new item per window")
        analyzer.chunks.forEach { chunk ->
            val read = (chunk.metadata["end_index"] as Int) - (chunk.metadata["context_start_index"] as Int)
            assertTrue(read <= 2, "window read $read items: ${chunk.metadata}")
        }
        assertEquals("c", analyzer.chunks[2].text)
        assertEquals("b", analyzer.chunks[2].metadata[AbstractIncrementalAnalyzer.PRECEDING_TEXT_KEY])
    }

    @Test
    fun `B1 a first batch that fills the window is read whole, with no room left for earlier items`() {
        val store = InMemoryChunkHistoryStore()
        val config = WindowConfig(windowSize = 4, overlapSize = 2, triggerInterval = 4)
        val analyzer = RecordingAnalyzer(store, config)
        val source = ListSource("src", fourItems.toMutableList())

        assertNotNull(analyzer.analyze(source, context))

        assertEquals(1, analyzer.chunks.size)
        assertEquals(fourItemText, analyzer.chunks.single().text)
        assertEquals(4, store.getLastBookmark(BookmarkKey(contextId, "src"))?.endIndex)
        assertTrue(AbstractIncrementalAnalyzer.PRECEDING_TEXT_KEY !in analyzer.chunks.single().metadata)
    }

    @Test
    fun `B2 with triggerInterval 0 a batch is everything waiting, up to windowSize`() {
        val store = InMemoryChunkHistoryStore()
        val config = WindowConfig(windowSize = 3, overlapSize = 1, triggerInterval = 0)
        val analyzer = RecordingAnalyzer(store, config)
        val source = ListSource("src", mutableListOf("a", "b", "c", "d", "e"))

        while (analyzer.analyze(source, context) != null) Unit

        assertEquals(listOf("a\nb\nc", "d\ne"), analyzer.chunks.map { it.text })
        assertEquals(5, store.getLastBookmark(BookmarkKey(contextId, "src"))?.endIndex)
    }

    @Test
    fun `B3 with triggerInterval 0 a short batch still shows the earlier items`() {
        val config = WindowConfig(windowSize = 4, overlapSize = 2, triggerInterval = 0)
        val analyzer = RecordingAnalyzer(InMemoryChunkHistoryStore(), config)
        val source = ListSource("src", mutableListOf("Alice joined Acme."))
        assertNotNull(analyzer.analyze(source, context))
        source.items += "She works in Paris."

        assertNotNull(analyzer.analyze(source, context))

        val second = analyzer.chunks[1]
        assertEquals("She works in Paris.", second.text)
        assertEquals("Alice joined Acme.", second.metadata[AbstractIncrementalAnalyzer.PRECEDING_TEXT_KEY])
    }

    @Test
    fun `B3 analyzeNow with fewer items waiting than the trigger still shows the earlier items`() {
        val store = InMemoryChunkHistoryStore()
        val config = WindowConfig(windowSize = 4, overlapSize = 2, triggerInterval = 4)
        val analyzer = RecordingAnalyzer(store, config)
        val source = ListSource("src", fourItems.toMutableList())
        assertNotNull(analyzer.analyze(source, context))
        source.items += "e"

        assertNotNull(analyzer.analyzeNow(source, context))

        val forced = analyzer.chunks[1]
        assertEquals("e", forced.text)
        assertEquals("c\nd", forced.metadata[AbstractIncrementalAnalyzer.PRECEDING_TEXT_KEY])
        assertEquals(5, store.getLastBookmark(BookmarkKey(contextId, "src"))?.endIndex)
    }

    @Test
    fun `B4 the largest windowSize does not overflow on the second batch`() {
        val store = InMemoryChunkHistoryStore()
        val config = WindowConfig(windowSize = Int.MAX_VALUE, overlapSize = 1, triggerInterval = 0)
        val analyzer = RecordingAnalyzer(store, config)
        val source = ListSource("src", mutableListOf("a"))
        assertNotNull(analyzer.analyze(source, context))
        source.items += "b"

        assertNotNull(analyzer.analyze(source, context))

        assertEquals("b", analyzer.chunks[1].text)
        assertEquals("a", analyzer.chunks[1].metadata[AbstractIncrementalAnalyzer.PRECEDING_TEXT_KEY])
        assertEquals(2, store.getLastBookmark(BookmarkKey(contextId, "src"))?.endIndex)
    }

    @Test
    fun `F1 a formatter that reverses its input does not swap earlier and new items`() {
        val reversing = object : IncrementalSourceFormatter<String> {
            override fun format(items: List<String>): String {
                java.util.Collections.reverse(items)
                return items.joinToString("\n")
            }
        }
        val mutableSource = object : IncrementalSource<String> {
            val items = mutableListOf("A")
            override val id = "src"
            override val size: Int get() = items.size
            override fun getItems(start: Int, end: Int): List<String> = ArrayList(items.subList(start, end))
        }
        val store = InMemoryChunkHistoryStore()
        val config = WindowConfig(windowSize = 4, overlapSize = 1, triggerInterval = 1)
        val analyzer = RecordingAnalyzer(store, config, reversing)
        assertNotNull(analyzer.analyze(mutableSource, context))
        mutableSource.items += "B"

        assertNotNull(analyzer.analyze(mutableSource, context))

        assertEquals("B", analyzer.chunks[1].text)
        assertEquals("A", analyzer.chunks[1].metadata[AbstractIncrementalAnalyzer.PRECEDING_TEXT_KEY])
        assertEquals(2, store.getLastBookmark(BookmarkKey(contextId, "src"))?.endIndex)
    }

    @Test
    fun `R2 two sources whose ids UTF-8 cannot tell apart are both analysed from one history`() {
        val store = InMemoryChunkHistoryStore()
        val analyzer = RecordingAnalyzer(store)

        assertNotNull(analyzer.analyze(ListSource("src?", fourItems.toMutableList()), context))
        assertNotNull(analyzer.analyze(ListSource("src\uD800", fourItems.toMutableList()), context))

        assertEquals(2, analyzer.chunks.size)
    }

    @Test
    fun `R2 a hash of text alone already in the history does not stop a batch`() {
        val store = InMemoryChunkHistoryStore()
        // A text-only hash of the window, as older versions recorded, and a text-only hash of the
        // string an earlier build of this branch hashed for the same batch.
        val textOnly = listOf(
            fourItemText,
            listOf("src", "0", fourItemText).joinToString("") { "${it.length}:$it" },
        )
        textOnly.forEachIndexed { i, text ->
            store.recordProcessed(
                ProcessedChunkRecord(
                    bookmarkKey = BookmarkKey(contextId, "elsewhere-$i"),
                    hashKey = HashKey(contextId, Sha256ContentHasher.hash(text)),
                    startIndex = 0,
                    endIndex = 4,
                    processedAt = java.time.Instant.EPOCH,
                )
            )
        }
        val analyzer = RecordingAnalyzer(store)

        assertNotNull(analyzer.analyze(ListSource("src", fourItems.toMutableList()), context))
        assertEquals(1, analyzer.chunks.size)
    }
}
