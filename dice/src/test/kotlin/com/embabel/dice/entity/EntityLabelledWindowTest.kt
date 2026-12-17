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
package com.embabel.dice.entity

import com.embabel.agent.core.ContextId
import com.embabel.agent.core.DataDictionary
import com.embabel.agent.rag.model.Chunk
import com.embabel.dice.common.ExistingEntity
import com.embabel.dice.common.NewEntity
import com.embabel.dice.common.SourceAnalysisContext
import com.embabel.dice.common.SuggestedEntities
import com.embabel.dice.common.SuggestedEntity
import com.embabel.dice.common.resolver.InMemoryEntityResolver
import com.embabel.dice.incremental.InMemoryChunkHistoryStore
import com.embabel.dice.incremental.IncrementalSource
import com.embabel.dice.incremental.IncrementalSourceFormatter
import com.embabel.dice.incremental.ItemwiseFormatter
import com.embabel.dice.incremental.WindowConfig
import com.embabel.dice.text2graph.builder.Person
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Entity extraction over the labelled incremental windows: the extractor sees the item labels in
 * the text, and the same entity read in two overlapping windows resolves to the one entity, with
 * nothing about it changed.
 */
class EntityLabelledWindowTest {

    private val schema = DataDictionary.fromClasses("entity-labelled-window", Person::class.java)

    /** Suggests Alice for each window that mentions her, and records the text of every chunk it is given. */
    private class RecordingExtractor : EntityExtractor {
        val texts = mutableListOf<String>()

        override fun suggestEntities(chunk: Chunk, context: SourceAnalysisContext): SuggestedEntities {
            texts += chunk.text
            val entities = if ("Alice" in chunk.text) {
                listOf(SuggestedEntity(labels = listOf("Person"), name = "Alice", summary = "Works at Acme", chunkId = chunk.id))
            } else {
                emptyList()
            }
            return SuggestedEntities(suggestedEntities = entities, sourceText = chunk.text)
        }
    }

    @Test
    fun `i - entity extraction reads the labelled windows and resolves the same entity in both unchanged`() {
        val extractor = RecordingExtractor()
        val analyzer = EntityIncrementalAnalyzer(
            pipeline = EntityPipeline.withExtractor(extractor),
            historyStore = InMemoryChunkHistoryStore(),
            formatter = object : IncrementalSourceFormatter<String>, ItemwiseFormatter {
                override fun format(items: List<String>): String = items.joinToString("\n")
            },
            config = WindowConfig(windowSize = 4, overlapSize = 1, triggerInterval = 1),
        )
        val context = SourceAnalysisContext(
            schema = schema,
            entityResolver = InMemoryEntityResolver(),
            contextId = ContextId("entity-labelled-window"),
        )
        val messages = mutableListOf("Bob: How is work?", "Alice: I work at Acme.")
        val source = object : IncrementalSource<String> {
            override val id: String = "conv"
            override val size: Int get() = messages.size
            override fun getItems(start: Int, end: Int): List<String> = messages.subList(start, end).toList()
        }

        val first = analyzer.analyze(source, context)!!
        messages += "Bob: Good for you."
        val second = analyzer.analyze(source, context)!!

        assertEquals(
            listOf(
                "--- item 1 ---\nBob: How is work?\n\n--- item 2 ---\nAlice: I work at Acme.",
                "--- item 1 ---\nAlice: I work at Acme.\n\n--- item 2 ---\nBob: Good for you.",
            ),
            extractor.texts,
        )

        val created = first.entityResolutions.resolutions.single()
        assertTrue(created is NewEntity, "first window: $created")
        assertEquals(1, first.entityExtractionStats.newCount)

        val found = second.entityResolutions.resolutions.single()
        assertTrue(found is ExistingEntity, "second window: $found")
        assertEquals(0, second.entityExtractionStats.newCount)
        val original = created.recommended!!
        val resolved = found.recommended!!
        assertEquals(original.id, resolved.id)
        assertEquals(original.name, resolved.name)
        assertEquals(original.description, resolved.description)
        assertEquals(original.labels(), resolved.labels())
        assertEquals(original.properties, resolved.properties)
        assertEquals(created.suggested.confidence, found.suggested.confidence)
    }
}
