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
package com.embabel.dice.storage

import com.embabel.agent.api.common.Ai
import com.embabel.agent.core.ContextId
import com.embabel.agent.core.DataDictionary
import com.embabel.agent.rag.model.Chunk
import com.embabel.agent.rag.service.support.InMemoryNamedEntityDataRepository
import com.embabel.common.ai.model.LlmOptions
import com.embabel.dice.common.Resolutions
import com.embabel.dice.common.SourceAnalysisContext
import com.embabel.dice.common.SuggestedEntities
import com.embabel.dice.common.SuggestedEntityResolution
import com.embabel.dice.common.filter.MentionFilter
import com.embabel.dice.common.resolver.AlwaysCreateEntityResolver
import com.embabel.dice.pipeline.PropositionPipeline
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.PropositionExtractor
import com.embabel.dice.proposition.SuggestedProposition
import com.embabel.dice.proposition.SuggestedPropositions
import com.embabel.dice.proposition.revision.LlmPropositionReviser
import com.embabel.dice.proposition.revision.RevisionResult
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest

/**
 * A replay must leave a Drivine-stored proposition as it was. The in-memory store already keeps
 * that rule. This checks the graph round trip: process a chunk, persist it, process the same
 * chunk again, and compare the stored row.
 */
@SpringBootTest(classes = [TestApplication::class])
abstract class DrivineReplayIntegrationTest {

    @Autowired
    private lateinit var repository: DrivinePropositionRepository

    @AfterEach
    fun cleanUp() {
        repository.clearAll()
    }

    @Test
    fun `a replay leaves a Drivine-stored proposition unchanged`() {
        val schema = DataDictionary.fromClasses("replay")
        val contextId = ContextId("replay-ctx")
        val entities = InMemoryNamedEntityDataRepository(schema)
        val pipeline = PropositionPipeline
            .withExtractor(OnePropositionPerChunk)
            .withRevision(LlmPropositionReviser(llmOptions = LlmOptions(), ai = unusedAi()), repository)
        val context = SourceAnalysisContext(
            schema = schema,
            entityResolver = AlwaysCreateEntityResolver,
            contextId = contextId,
        )
        val chunk = Chunk.create(text = "Alice knows Bob", parentId = "doc", id = "chunk-replay")

        pipeline.processChunk(chunk, context).persist(repository, entities)
        // Lean findAll omits provenance on this backend. Load the stored row with it, so the
        // comparison is the proposition the graph actually holds.
        val stored = repository.findAll(withProvenance = true).single()

        val replay = pipeline.processChunk(chunk, context)
        val result = replay.revisionResults.single() as RevisionResult.Merged
        assertEquals(result.original, result.revised, "the reviser must treat the second pass as a replay")
        replay.persist(repository, entities)

        val after = repository.findById(stored.id)!!
        assertEquals(1, repository.findAll().size, "a replay must not insert a second proposition")
        assertEquals(stored, after)
        assertEquals(stored.reinforceCount, after.reinforceCount)
        assertEquals(stored.confidence, after.confidence)
        assertEquals(stored.decay, after.decay)
        assertEquals(stored.created, after.created)
        assertEquals(stored.contentRevised, after.contentRevised)
        assertEquals(stored.metadataRevised, after.metadataRevised)
        assertEquals(stored.lastAccessed, after.lastAccessed)
        assertTrue(after.grounding.contains("chunk-replay"))
    }

    /** Turns the chunk into one proposition with the chunk's text and no mentions. */
    private object OnePropositionPerChunk : PropositionExtractor {
        override fun extract(chunk: Chunk, context: SourceAnalysisContext): SuggestedPropositions =
            SuggestedPropositions(
                chunkId = chunk.id,
                propositions = listOf(
                    SuggestedProposition(text = chunk.text, mentions = emptyList(), confidence = 0.9),
                ),
            )

        override fun toSuggestedEntities(
            suggestedPropositions: SuggestedPropositions,
            context: SourceAnalysisContext,
            sourceText: String?,
            mentionFilter: MentionFilter?,
        ): SuggestedEntities = SuggestedEntities(suggestedEntities = emptyList(), sourceText = sourceText)

        override fun resolvePropositions(
            suggestedPropositions: SuggestedPropositions,
            resolutions: Resolutions<SuggestedEntityResolution>,
            context: SourceAnalysisContext,
        ): List<Proposition> = suggestedPropositions.propositions.map {
            Proposition(
                contextId = context.contextId,
                text = it.text,
                mentions = emptyList(),
                confidence = it.confidence,
                grounding = listOf(suggestedPropositions.chunkId),
            )
        }
    }

    /** The replay path matches on canonical text and must not call the model. */
    private fun unusedAi(): Ai = java.lang.reflect.Proxy.newProxyInstance(
        Ai::class.java.classLoader,
        arrayOf(Ai::class.java),
    ) { proxy, method, args ->
        when (method.name) {
            "toString" -> "unused-ai"
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === args?.get(0)
            else -> error("LLM should not be called: ${method.name}")
        }
    } as Ai
}
