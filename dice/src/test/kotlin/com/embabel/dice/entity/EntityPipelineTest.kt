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
import com.embabel.dice.common.SourceAnalysisContext
import com.embabel.dice.common.SuggestedEntities
import com.embabel.dice.common.SuggestedEntity
import com.embabel.dice.common.resolver.AlwaysCreateEntityResolver
import com.embabel.dice.text2graph.builder.Person
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class EntityPipelineTest {

    private val schema = DataDictionary.fromClasses("test", Person::class.java)

    private val context = SourceAnalysisContext(
        schema = schema,
        entityResolver = AlwaysCreateEntityResolver,
        contextId = ContextId("test-context"),
        mintNewEntities = true,
    )

    @Test
    fun `same entity in a later chunk resolves as existing`() {
        val pipeline = EntityPipeline.withExtractor(MentionExtractor())
        val result = pipeline.process(
            listOf(
                Chunk(id = "chunk-1", text = "Alice", metadata = emptyMap(), parentId = ""),
                Chunk(id = "chunk-2", text = "Alice", metadata = emptyMap(), parentId = ""),
            ),
            context,
        )

        assertEquals(1, result.chunkResults[0].newEntities().size)
        assertEquals(1, result.chunkResults[1].updatedEntities().size)
        assertEquals("Alice", result.chunkResults[1].updatedEntities().single().name)
    }

    private class MentionExtractor : EntityExtractor {
        override fun suggestEntities(chunk: Chunk, context: SourceAnalysisContext): SuggestedEntities {
            return SuggestedEntities(
                suggestedEntities = listOf(
                    SuggestedEntity(
                        labels = listOf("Person"),
                        name = chunk.text,
                        summary = "Entity: ${chunk.text}",
                        chunkId = chunk.id,
                    ),
                ),
                sourceText = chunk.text,
            )
        }
    }
}
