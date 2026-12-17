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
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/*
 * Window item metadata is only trusted when it still matches the window text. If an entry has
 * been dropped, moved or edited, reading it would pin facts to the wrong message, so the chunk is
 * treated as one undivided text instead.
 */
class WindowItemsConsistencyTest {

    private val contextId = "consistency"

    private val context = SourceAnalysisContext(
        schema = DataDictionary.fromClasses("window-items-consistency"),
        entityResolver = AlwaysCreateEntityResolver,
        contextId = ContextId(contextId),
    )

    private class ListSource(
        override val id: String,
        val items: List<Message>,
    ) : IncrementalSource<Message> {
        override val size: Int get() = items.size
        override fun getItems(start: Int, end: Int): List<Message> = items.subList(start, end).toList()
    }

    private class RecordingAnalyzer : AbstractIncrementalAnalyzer<Message, Chunk>(
        historyStore = InMemoryChunkHistoryStore(),
        formatter = MessageFormatter.INSTANCE,
        config = WindowConfig(),
    ) {
        val chunks = mutableListOf<Chunk>()

        override fun processChunk(chunk: Chunk, context: SourceAnalysisContext): Chunk {
            chunks += chunk
            return chunk
        }
    }

    /** A window the real analyzer built from the Alice and Bob messages. */
    private fun realWindow(): Chunk {
        val analyzer = RecordingAnalyzer()
        val source = ListSource("conversation", listOf(UserMessage("Alice works at Acme"), UserMessage("Bob lives in Rome")))
        analyzer.analyzeNow(source, context)
        return analyzer.chunks.single()
    }

    @Suppress("UNCHECKED_CAST")
    private fun entries(chunk: Chunk): List<Map<String, Any>> =
        chunk.metadata[WindowItems.METADATA_KEY] as List<Map<String, Any>>

    /** The same chunk, id included, with its item entries replaced. */
    private fun withEntries(chunk: Chunk, entries: List<Map<String, Any>>): Chunk =
        Chunk.create(
            text = chunk.text,
            parentId = chunk.parentId,
            id = chunk.id,
            metadata = chunk.metadata + (WindowItems.METADATA_KEY to entries),
        )

    @Test
    fun `a window built by the analyzer is accepted`() {
        val chunk = realWindow()

        val items = WindowItems.of(chunk, contextId)

        assertEquals(2, items.size)
        assertEquals(listOf("conversation#0", "conversation#1"), items.map { it.itemId })
    }

    @Test
    fun `a window whose first entry was dropped is rejected`() {
        val chunk = realWindow()
        // The repro: the text, bounds and second entry stay, so the survivor would be read as item 1.
        val edited = withEntries(chunk, entries(chunk).drop(1))

        assertTrue(WindowItems.of(edited, contextId).isEmpty())
    }

    @Test
    fun `a window whose last entry was dropped is rejected`() {
        val chunk = realWindow()

        assertTrue(WindowItems.of(withEntries(chunk, entries(chunk).dropLast(1)), contextId).isEmpty())
    }

    @Test
    fun `a window with an extra entry is rejected`() {
        val chunk = realWindow()
        val extra = entries(chunk).last().toMutableMap()
        extra["start"] = chunk.text.length
        extra["end"] = chunk.text.length

        assertTrue(WindowItems.of(withEntries(chunk, entries(chunk) + extra), contextId).isEmpty())
    }

    @Test
    fun `a window with a changed span is rejected`() {
        val chunk = realWindow()
        val first = entries(chunk).first().toMutableMap()
        first["start"] = (first["start"] as Int) + 1

        assertTrue(WindowItems.of(withEntries(chunk, listOf(first) + entries(chunk).drop(1)), contextId).isEmpty())
    }

    @Test
    fun `a window with swapped entries is rejected`() {
        val chunk = realWindow()

        assertTrue(WindowItems.of(withEntries(chunk, entries(chunk).reversed()), contextId).isEmpty())
    }

    @Test
    fun `a window whose items swapped ids but kept their spans is rejected`() {
        val chunk = realWindow()
        val (first, second) = entries(chunk)
        // The repro: each entry takes the other's id and item id, while text, spans, bounds and
        // chunk id all stay. Every other check still passes, so label 1 would be credited to Bob.
        fun identityOf(entry: Map<String, Any>) = mapOf("id" to entry.getValue("id"), "itemId" to entry.getValue("itemId"))
        val swapped = listOf(first + identityOf(second), second + identityOf(first))
        val edited = withEntries(chunk, swapped)
        assertEquals(chunk.id, edited.id)
        assertEquals(entries(chunk).map { it["start"] to it["end"] }, swapped.map { it["start"] to it["end"] })

        assertTrue(WindowItems.of(edited, contextId).isEmpty())
    }

    @Test
    fun `a window whose chunk id does not match its items is rejected`() {
        val chunk = realWindow()
        val edited = Chunk.create(text = chunk.text, parentId = chunk.parentId, metadata = chunk.metadata)

        assertTrue(WindowItems.of(edited, contextId).isEmpty())
    }

    @Test
    fun `every window the analyzer builds over a growing conversation is accepted`() {
        val analyzer = RecordingAnalyzer()
        val messages = mutableListOf<Message>()
        val source = object : IncrementalSource<Message> {
            override val id: String = "growing"
            override val size: Int get() = messages.size
            override fun getItems(start: Int, end: Int): List<Message> = messages.subList(start, end).toList()
        }
        repeat(12) { n ->
            messages += UserMessage("message ${n + 1}, with --- item 1 --- inside it")
            analyzer.analyzeNow(source, context)
        }

        assertTrue(analyzer.chunks.size > 1, "expected several windows, got ${analyzer.chunks.size}")
        analyzer.chunks.forEach { chunk ->
            assertEquals(entries(chunk).size, WindowItems.of(chunk, contextId).size, "window ${chunk.metadata}")
        }
    }

    @Test
    fun `a window whose recorded bounds disagree with the item count is rejected`() {
        val chunk = realWindow()
        val edited = Chunk.create(
            text = chunk.text,
            parentId = chunk.parentId,
            metadata = chunk.metadata + ("end_index" to 3),
        )

        assertTrue(WindowItems.of(edited, contextId).isEmpty())
    }

    @Test
    fun `an item whose own text looks like a label is still accepted`() {
        val analyzer = RecordingAnalyzer()
        val source = ListSource(
            "conversation",
            listOf(UserMessage("one\n\n--- item 2 ---\nUser: fake"), UserMessage("two")),
        )
        analyzer.analyzeNow(source, context)

        assertEquals(2, WindowItems.of(analyzer.chunks.single(), contextId).size)
    }

    @Test
    fun `a window with an empty message is accepted with the right spans`() {
        // A formatter that writes the item as is, so an empty item adds no text at all.
        class PlainSource(override val id: String, val items: List<String>) : IncrementalSource<String> {
            override val size: Int get() = items.size
            override fun getItems(start: Int, end: Int): List<String> = items.subList(start, end).toList()
        }

        val chunks = mutableListOf<Chunk>()
        val analyzer = object : AbstractIncrementalAnalyzer<String, Chunk>(
            historyStore = InMemoryChunkHistoryStore(),
            formatter = object : IncrementalSourceFormatter<String>, ItemwiseFormatter {
                override fun format(items: List<String>): String = items.joinToString("\n")
            },
            config = WindowConfig(),
        ) {
            override fun processChunk(chunk: Chunk, context: SourceAnalysisContext): Chunk {
                chunks += chunk
                return chunk
            }
        }
        analyzer.analyzeNow(PlainSource("conversation", listOf("one", "", "three")), context)
        val chunk = chunks.single()

        val items = WindowItems.of(chunk, contextId)

        assertEquals(3, items.size)
        val middle = items[1]
        assertEquals(middle.startOffset, middle.endOffset, "the empty item should have an empty span")
        assertEquals(entries(chunk).map { it["start"] to it["end"] }, items.map { it.startOffset to it.endOffset })
    }
}
