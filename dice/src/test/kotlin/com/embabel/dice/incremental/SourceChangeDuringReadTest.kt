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
import com.embabel.chat.Message
import com.embabel.chat.UserMessage
import com.embabel.dice.common.SourceAnalysisContext
import com.embabel.dice.common.resolver.AlwaysCreateEntityResolver
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/*
 * The analyzer reads a window's message bodies and their ids in separate calls. If the source
 * reorders itself in between, a body could be labelled with another message's id, and a fact would
 * be credited to the wrong message. These tests check that the analyzer notices the change and
 * reads the window again instead.
 */
class SourceChangeDuringReadTest {

    private val context = SourceAnalysisContext(
        schema = DataDictionary.fromClasses("source-change-during-read"),
        entityResolver = AlwaysCreateEntityResolver,
        contextId = ContextId("source-change-during-read"),
    )

    private val alice = "m1" to "Alice works at Acme"
    private val bob = "m2" to "Bob lives in London"

    /**
     * A source of messages that carry their own ids. [beforeItemId] and [beforeGetItems] run before
     * every call of that kind, so a test can change the source in the middle of a read.
     */
    private class MessageSource(var entries: List<Pair<String, String>>) : IncrementalSource<Message> {
        var beforeItemId: () -> Unit = {}
        var beforeGetItems: () -> Unit = {}

        override val id = "conversation"
        override val size: Int get() = entries.size

        override fun getItems(start: Int, end: Int): List<Message> {
            beforeGetItems()
            return entries.subList(start, end).map { UserMessage(it.second) }
        }

        override fun itemId(index: Int): String {
            beforeItemId()
            return entries[index].first
        }
    }

    /** Uses the default message formatter and window settings, and keeps every window it analyses. */
    private class RecordingAnalyzer(store: ChunkHistoryStore) : AbstractIncrementalAnalyzer<Message, Chunk>(
        historyStore = store,
        formatter = MessageFormatter.INSTANCE,
        config = WindowConfig(),
    ) {
        val chunks = mutableListOf<Chunk>()

        override fun processChunk(chunk: Chunk, context: SourceAnalysisContext): Chunk {
            chunks += chunk
            return chunk
        }
    }

    /** Checks that every item in [chunk] sits next to its own message body. */
    private fun assertEachBodyHasItsOwnId(chunk: Chunk, expected: Map<String, String>) {
        @Suppress("UNCHECKED_CAST")
        val items = chunk.metadata[WindowItems.METADATA_KEY] as List<Map<String, Any>>
        assertEquals(expected.keys, items.map { it["itemId"] }.toSet())
        items.forEach {
            val body = chunk.text.substring(it["start"] as Int, it["end"] as Int)
            val itemId = it["itemId"] as String
            assertTrue(
                body.contains(expected.getValue(itemId)),
                "item $itemId is labelled on the text \"$body\"",
            )
        }
    }

    @Test
    fun `a source that reorders itself while ids are read still pairs each body with its own id`() {
        val analyzer = RecordingAnalyzer(InMemoryChunkHistoryStore())
        val source = MessageSource(listOf(alice, bob))
        var reversed = false
        source.beforeItemId = {
            if (!reversed) {
                reversed = true
                source.entries = source.entries.reversed()
            }
        }

        assertNotNull(analyzer.analyzeNow(source, context))

        assertTrue(reversed, "the source was never reordered, so the test proves nothing")
        assertEquals(1, analyzer.chunks.size)
        assertEachBodyHasItsOwnId(analyzer.chunks.single(), mapOf(alice, bob))
    }

    /**
     * A source like the conversation one: it hands out a live view of its own list, so a swap shows
     * up in a window that was already returned. The messages themselves never change.
     */
    private class LiveViewSource(
        val messages: MutableList<Message>,
        val ids: MutableList<String>,
    ) : IncrementalSource<Message> {
        var beforeItemId: () -> Unit = {}

        override val id = "live-conversation"
        override val size: Int get() = messages.size

        override fun getItems(start: Int, end: Int): List<Message> = messages.subList(start, end)

        override fun itemId(index: Int): String {
            beforeItemId()
            return ids[index]
        }
    }

    @Test
    fun `a live view that swaps before the ids are read still pairs each body with its own id`() {
        val analyzer = RecordingAnalyzer(InMemoryChunkHistoryStore())
        val source = LiveViewSource(
            messages = mutableListOf(UserMessage(alice.second), UserMessage(bob.second)),
            ids = mutableListOf(alice.first, bob.first),
        )
        var swapped = false
        source.beforeItemId = {
            if (!swapped) {
                swapped = true
                source.messages.reverse()
                source.ids.reverse()
            }
        }

        assertNotNull(analyzer.analyzeNow(source, context))

        assertTrue(swapped, "the source was never swapped, so the test proves nothing")
        assertEquals(1, analyzer.chunks.size)
        assertEachBodyHasItsOwnId(analyzer.chunks.single(), mapOf(alice, bob))
    }

    @Test
    fun `a source that keeps changing leaves the window unrecorded for a later call`() {
        val store = InMemoryChunkHistoryStore()
        val analyzer = RecordingAnalyzer(store)
        val source = MessageSource(listOf(alice, bob))
        source.beforeGetItems = { source.entries = source.entries.reversed() }

        assertNull(analyzer.analyzeNow(source, context))

        assertTrue(analyzer.chunks.isEmpty(), "a window read from a changing source was analysed")
        assertNull(store.getLastBookmark(BookmarkKey(context.contextId, source.id)))

        // Once the source settles, the same window is analysed.
        source.beforeGetItems = {}
        assertNotNull(analyzer.analyzeNow(source, context))
        assertEquals(1, analyzer.chunks.size)
        assertEachBodyHasItsOwnId(analyzer.chunks.single(), mapOf(alice, bob))
    }

    @Test
    fun `a stable source is analysed once and then skipped`() {
        val analyzer = RecordingAnalyzer(InMemoryChunkHistoryStore())
        val source = MessageSource(listOf(alice, bob))

        assertNotNull(analyzer.analyzeNow(source, context))
        assertNull(analyzer.analyzeNow(source, context))

        assertEquals(1, analyzer.chunks.size)
        assertEachBodyHasItsOwnId(analyzer.chunks.single(), mapOf(alice, bob))
    }
}
