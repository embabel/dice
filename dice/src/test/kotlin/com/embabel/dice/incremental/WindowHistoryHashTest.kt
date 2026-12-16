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
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/*
 * The already-processed check must notice when an edit moves text from one message into its
 * neighbour. Moving the text across a boundary can leave the window text and the item ids exactly
 * as they were, so only the item boundaries tell the two windows apart.
 */
class WindowHistoryHashTest {

    private val context = SourceAnalysisContext(
        schema = DataDictionary.fromClasses("window-history-hash"),
        entityResolver = AlwaysCreateEntityResolver,
        contextId = ContextId("window-history-hash"),
    )

    /**
     * A source whose messages can be swapped out between calls. Item ids come from the position,
     * so an edited message keeps its id.
     */
    private class ListSource(
        override val id: String,
        var items: List<Message>,
    ) : IncrementalSource<Message> {
        override val size: Int get() = items.size
        override fun getItems(start: Int, end: Int): List<Message> = items.subList(start, end).toList()
    }

    /**
     * Uses the default message formatter and window settings, and keeps every window it analyses.
     */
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

    private fun users(vararg bodies: String): List<Message> = bodies.map { UserMessage(it) }

    // This is what the window puts between message 1 and message 2, so a body that contains it
    // reads exactly like a message boundary.
    private val boundary = "\n\n--- item 2 ---\nUser: "

    @Test
    fun `an edit that moves text across a message boundary is analysed again`() {
        val analyzer = RecordingAnalyzer(InMemoryChunkHistoryStore())
        val source = ListSource("conversation", users("A${boundary}B", "C"))
        assertNotNull(analyzer.analyzeNow(source, context))

        source.items = users("A", "B${boundary}C")
        val edited = analyzer.analyzeNow(source, context)

        assertNotNull(edited, "the edited window was skipped as if it had already been processed")
        assertEquals(2, analyzer.chunks.size)
        val (first, second) = analyzer.chunks
        // The setup only proves something if the two windows really look the same apart from
        // where the messages start and end.
        assertEquals(first.text, second.text)
        assertNotEquals(
            first.metadata[WindowItems.METADATA_KEY],
            second.metadata[WindowItems.METADATA_KEY],
        )
    }

    @Test
    fun `the same messages analysed again are still skipped`() {
        val analyzer = RecordingAnalyzer(InMemoryChunkHistoryStore())
        val source = ListSource("conversation", users("A${boundary}B", "C"))
        assertNotNull(analyzer.analyzeNow(source, context))

        source.items = users("A${boundary}B", "C")
        val replay = analyzer.analyzeNow(source, context)

        assertNull(replay)
        assertEquals(1, analyzer.chunks.size)
    }
}
