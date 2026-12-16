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

import com.embabel.agent.api.common.Ai
import com.embabel.agent.core.ContextId
import com.embabel.agent.core.DataDictionary
import com.embabel.agent.rag.model.Chunk
import com.embabel.common.ai.model.LlmOptions
import com.embabel.dice.common.Resolutions
import com.embabel.dice.common.SourceAnalysisContext
import com.embabel.dice.common.SuggestedEntityResolution
import com.embabel.dice.common.resolver.AlwaysCreateEntityResolver
import com.embabel.dice.proposition.SuggestedProposition
import com.embabel.dice.proposition.SuggestedPropositions
import com.embabel.dice.proposition.extraction.LlmPropositionExtractor
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * Window item ids count only in the context the window was built for, and a suggestion's
 * grounding is kept only when it holds ids rather than raw model labels.
 */
class WindowItemOwnershipTest {

    private val sourceId = "conversation-1"
    private val texts = listOf("user: I moved to Lisbon.", "assistant: How is it?")

    /** A window chunk built the way the analyzer builds one for [contextId]. */
    private fun window(contextId: String, withSourceId: Boolean = true): Chunk {
        val text = StringBuilder()
        val entries = texts.mapIndexed { index, itemText ->
            if (index > 0) text.append("\n\n")
            text.append("--- item ${index + 1} ---\n")
            val start = text.length
            text.append(itemText)
            val itemId = "msg-${index + 1}"
            mapOf(
                "id" to WindowItems.groundingId(contextId, sourceId, itemId),
                "itemId" to itemId,
                "start" to start,
                "end" to text.length,
            )
        }
        val metadata = mutableMapOf<String, Any>("source_type" to "incremental", WindowItems.METADATA_KEY to entries)
        if (withSourceId) metadata["source_id"] = sourceId
        return Chunk.create(text = text.toString(), parentId = sourceId, metadata = metadata)
    }

    @Test
    fun `a a window built for a context gives its items in that context`() {
        val chunk = window("A")

        val items = WindowItems.of(chunk, "A")

        assertEquals(WindowItems.of(chunk), items)
        assertEquals(
            listOf(
                WindowItems.groundingId("A", sourceId, "msg-1"),
                WindowItems.groundingId("A", sourceId, "msg-2"),
            ),
            items.map { it.id },
        )
    }

    @Test
    fun `b the same window gives no items in another context`() {
        val chunk = window("A")

        assertEquals(2, WindowItems.of(chunk).size)
        assertEquals(emptyList<WindowItem>(), WindowItems.of(chunk, "B"))
    }

    @Test
    fun `c a window without a source id gives no items`() {
        val chunk = window("A", withSourceId = false)

        assertEquals(2, WindowItems.of(chunk).size)
        assertEquals(emptyList<WindowItem>(), WindowItems.of(chunk, "A"))
    }

    @Test
    fun `c a blank or non-string source id gives no items`() {
        val good = window("A")
        listOf<Any>(" ", 42).forEach { bad ->
            val chunk = Chunk.create(
                text = good.text,
                parentId = sourceId,
                metadata = good.metadata + ("source_id" to bad),
            )
            assertEquals(emptyList<WindowItem>(), WindowItems.of(chunk, "A"), "source_id=$bad")
        }
    }

    @Test
    fun `d resolvePropositions keeps grounding only when every value is a UUID`() {
        val uuid = WindowItems.groundingId("A", "src", "msg-1")
        val otherUuid = WindowItems.groundingId("A", "src", "msg-2")
        val context = SourceAnalysisContext(
            schema = DataDictionary.fromClasses("test"),
            entityResolver = AlwaysCreateEntityResolver,
            contextId = ContextId("A"),
        )
        val extractor = LlmPropositionExtractor.withLlm(LlmOptions()).withAi(mockk<Ai>())
        val suggested = SuggestedPropositions(
            chunkId = "ordinary",
            propositions = listOf(
                listOf("1"),
                emptyList(),
                listOf(uuid, "2"),
                listOf(uuid, otherUuid),
            ).mapIndexed { i, grounding -> SuggestedProposition(text = "Fact $i", confidence = 0.9, grounding = grounding) },
        )

        val groundings = extractor.resolvePropositions(
            suggested,
            Resolutions(setOf("ordinary"), emptyList<SuggestedEntityResolution>()),
            context,
        ).map { it.grounding }

        assertEquals(
            listOf(listOf("ordinary"), listOf("ordinary"), listOf("ordinary"), listOf(uuid, otherUuid)),
            groundings,
        )
    }
}
