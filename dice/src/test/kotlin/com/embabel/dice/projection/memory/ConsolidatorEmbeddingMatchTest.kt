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
package com.embabel.dice.projection.memory

import com.embabel.agent.core.ContextId
import com.embabel.common.ai.model.EmbeddingService
import com.embabel.dice.proposition.EntityMention
import com.embabel.dice.proposition.Proposition
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atMost
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/**
 * With an embedding service, the consolidator decides sameness by the cosine of the two texts'
 * vectors. Word overlap decides only for a pair where a proposition has no vector.
 */
class ConsolidatorEmbeddingMatchTest {

    private fun proposition(text: String, confidence: Double = 0.8, resolvedId: String? = null) = Proposition(
        contextId = ContextId("test-context"),
        text = text,
        mentions = resolvedId?.let { listOf(EntityMention(it, "Person", resolvedId = it)) } ?: emptyList(),
        confidence = confidence,
    )

    /** An embedding service that returns the given vector for each text, and an empty one for any other text. */
    private fun embeddings(vararg vectors: Pair<String, FloatArray>): EmbeddingService {
        val byText = mapOf(*vectors)
        val service = mock<EmbeddingService>()
        whenever(service.embed(any<String>())).thenAnswer { byText[it.getArgument<String>(0)] ?: FloatArray(0) }
        whenever(service.embed(any<List<String>>())).thenAnswer {
            it.getArgument<List<String>>(0).map { text -> byText[text] ?: FloatArray(0) }
        }
        return service
    }

    private fun failingEmbeddings(): EmbeddingService {
        val service = mock<EmbeddingService>()
        whenever(service.embed(any<String>())).thenThrow(IllegalStateException("embedding model unavailable"))
        whenever(service.embed(any<List<String>>())).thenThrow(IllegalStateException("embedding model unavailable"))
        return service
    }

    @Test
    fun `a paraphrase with close vectors reinforces the stored proposition`() {
        // The two texts share two words in eight, so word overlap scores them far below a match.
        val stored = proposition("The invoice was paid")
        val session = proposition("Payment for the invoice went through")
        val consolidator = DefaultMemoryConsolidator(
            embeddingService = embeddings(
                stored.text to floatArrayOf(1f, 0f, 0f),
                session.text to floatArrayOf(0.98f, 0.2f, 0f),
            ),
        )

        val result = consolidator.consolidate(listOf(session), listOf(stored))

        assertEquals(listOf(stored.id), result.reinforced.map { it.id })
        assertTrue(result.promoted.isEmpty(), "promoted ${result.promoted}")
        assertTrue(result.merged.isEmpty(), "merged ${result.merged}")
    }

    @Test
    fun `two claims sharing most words but far apart in vectors do not match`() {
        // Eight words in ten are shared, which word overlap scores as a merge.
        val stored = proposition("The invoice for 300 dollars was paid on Monday")
        val session = proposition("The invoice for 900 dollars was paid on Monday")
        val consolidator = DefaultMemoryConsolidator(
            embeddingService = embeddings(
                stored.text to floatArrayOf(1f, 0f, 0f),
                session.text to floatArrayOf(0f, 1f, 0f),
            ),
        )

        val result = consolidator.consolidate(listOf(session), listOf(stored))

        assertTrue(result.merged.isEmpty(), "merged ${result.merged}")
        assertTrue(result.reinforced.isEmpty(), "reinforced ${result.reinforced}")
        assertEquals(listOf(session.text), result.promoted.map { it.text })
    }

    @Test
    fun `a proposition with no vector falls back to word overlap`() {
        // Word overlap scores this pair 0.86, a merge. The session text gets an empty vector.
        val stored = proposition("Alice works at Acme", confidence = 0.6, resolvedId = "alice")
        val session = proposition("Alice works at Acme Corp", confidence = 0.3, resolvedId = "alice")
        val consolidator = DefaultMemoryConsolidator(
            embeddingService = embeddings(stored.text to floatArrayOf(1f, 0f, 0f)),
        )

        val result = consolidator.consolidate(listOf(session), listOf(stored))

        assertEquals(listOf(stored, session), result.merged.single().sources)
        assertTrue(result.promoted.isEmpty(), "promoted ${result.promoted}")
        assertTrue(result.discarded.isEmpty(), "discarded ${result.discarded}")
    }

    @Test
    fun `a proposition whose vector is all zeros falls back to word overlap`() {
        val stored = proposition("Alice works at Acme", confidence = 0.6, resolvedId = "alice")
        val session = proposition("Alice works at Acme Corp", confidence = 0.3, resolvedId = "alice")
        val consolidator = DefaultMemoryConsolidator(
            embeddingService = embeddings(
                stored.text to floatArrayOf(1f, 0f, 0f),
                session.text to floatArrayOf(0f, 0f, 0f),
            ),
        )

        val result = consolidator.consolidate(listOf(session), listOf(stored))

        assertEquals(listOf(stored, session), result.merged.single().sources)
    }

    @Test
    fun `vectors of different lengths fall back to word overlap`() {
        val stored = proposition("Alice works at Acme", confidence = 0.6, resolvedId = "alice")
        val session = proposition("Alice works at Acme Corp", confidence = 0.3, resolvedId = "alice")
        val consolidator = DefaultMemoryConsolidator(
            embeddingService = embeddings(
                stored.text to floatArrayOf(1f, 0f, 0f),
                session.text to floatArrayOf(1f, 0f),
            ),
        )

        val result = consolidator.consolidate(listOf(session), listOf(stored))

        assertEquals(listOf(stored, session), result.merged.single().sources)
    }

    @Test
    fun `a failed embedding call leaves only that proposition to word overlap`() {
        val invoice = proposition("The invoice was paid")
        val employer = proposition("Alice works at Acme", confidence = 0.6, resolvedId = "alice")
        val paraphrase = proposition("Payment for the invoice went through")
        val unembeddable = proposition("Alice works at Acme Corp", confidence = 0.3, resolvedId = "alice")
        val vectors = mapOf(
            invoice.text to floatArrayOf(1f, 0f, 0f),
            employer.text to floatArrayOf(0f, 1f, 0f),
            paraphrase.text to floatArrayOf(0.98f, 0.2f, 0f),
        )
        val service = mock<EmbeddingService>()
        whenever(service.embed(any<String>())).thenAnswer {
            vectors[it.getArgument<String>(0)] ?: throw IllegalStateException("text rejected")
        }
        whenever(service.embed(any<List<String>>())).thenAnswer {
            it.getArgument<List<String>>(0).map { text -> vectors[text] ?: throw IllegalStateException("text rejected") }
        }

        val result = DefaultMemoryConsolidator(embeddingService = service)
            .consolidate(listOf(paraphrase, unembeddable), listOf(invoice, employer))

        assertEquals(listOf(invoice.id), result.reinforced.map { it.id })
        assertEquals(listOf(employer, unembeddable), result.merged.single().sources)
        assertTrue(result.promoted.isEmpty(), "promoted ${result.promoted}")
    }

    @Test
    fun `an embedding service that fails leaves every pair to word overlap`() {
        val stored = proposition("Alice works at Acme", confidence = 0.6, resolvedId = "alice")
        val session = proposition("Alice works at Acme Corp", confidence = 0.3, resolvedId = "alice")
        val consolidator = DefaultMemoryConsolidator(embeddingService = failingEmbeddings())

        val result = consolidator.consolidate(listOf(session), listOf(stored))

        assertEquals(listOf(stored, session), result.merged.single().sources)
    }

    @Test
    fun `nothing is embedded when either side is empty`() {
        val service = embeddings()
        val consolidator = DefaultMemoryConsolidator(embeddingService = service)

        consolidator.consolidate(emptyList(), listOf(proposition("The invoice was paid")))
        consolidator.consolidate(listOf(proposition("Payment for the invoice went through")), emptyList())

        verify(service, never()).embed(any<String>())
        verify(service, never()).embed(any<List<String>>())
    }

    @Test
    fun `the texts are embedded in batches, each distinct text once`() {
        val stored = (1..100).map { proposition("Stored fact $it") }
        val session = listOf(proposition("Stored fact 1"), proposition("Session fact"))
        val service = embeddings()

        DefaultMemoryConsolidator(embeddingService = service).consolidate(session, stored)

        verify(service, times(2)).embed(any<List<String>>())
        verify(service, never()).embed(any<String>())
    }

    @Test
    fun `two claims on one topic stay two propositions`() {
        // A cosine of 0.8 is topical closeness for common embedding models, not sameness (#288).
        val stored = proposition("Alice will send the contract", confidence = 0.9)
        val session = proposition("Alice sent the contract")
        val consolidator = DefaultMemoryConsolidator(
            embeddingService = embeddings(
                stored.text to floatArrayOf(1f, 0f),
                session.text to floatArrayOf(0.8f, 0.6f),
            ),
        )

        val result = consolidator.consolidate(listOf(session), listOf(stored))

        assertTrue(result.merged.isEmpty(), "merged ${result.merged}")
        assertTrue(result.reinforced.isEmpty(), "reinforced ${result.reinforced}")
        assertEquals(listOf(session.text), result.promoted.map { it.text })
    }

    @Test
    fun `the embedding threshold decides a match between vectors`() {
        // The cosine of these two vectors is 0.8: no match at the default threshold, a merge at 0.75.
        val stored = proposition("The invoice was paid")
        val session = proposition("Payment for the invoice went through")
        val service = embeddings(
            stored.text to floatArrayOf(1f, 0f),
            session.text to floatArrayOf(0.8f, 0.6f),
        )

        val atDefault = DefaultMemoryConsolidator(embeddingService = service).consolidate(listOf(session), listOf(stored))
        val looser = DefaultMemoryConsolidator(embeddingService = service, embeddingSimilarityThreshold = 0.75)
            .consolidate(listOf(session), listOf(stored))

        assertTrue(atDefault.merged.isEmpty(), "merged ${atDefault.merged}")
        assertEquals(listOf(session.text), atDefault.promoted.map { it.text })
        assertEquals(listOf(stored, session), looser.merged.single().sources)
    }

    @Test
    fun `a batch that returns the wrong number of vectors is embedded one text at a time`() {
        val stored = proposition("The invoice was paid")
        val session = proposition("Payment for the invoice went through")
        val vectors = mapOf(
            stored.text to floatArrayOf(1f, 0f, 0f),
            session.text to floatArrayOf(0.98f, 0.2f, 0f),
        )
        val service = mock<EmbeddingService>()
        whenever(service.embed(any<String>())).thenAnswer { vectors.getValue(it.getArgument<String>(0)) }
        // One vector short: the texts can't be paired with their vectors.
        whenever(service.embed(any<List<String>>())).thenAnswer {
            it.getArgument<List<String>>(0).drop(1).map { text -> vectors.getValue(text) }
        }

        val result = DefaultMemoryConsolidator(embeddingService = service).consolidate(listOf(session), listOf(stored))

        assertEquals(listOf(stored.id), result.reinforced.map { it.id })
        verify(service, times(2)).embed(any<String>())
    }

    @Test
    fun `when the service dies mid-consolidation the rest fall back to word overlap`() {
        // The first batch of 64 texts embeds; the service is down for everything after it.
        val filler = (1..61).map { proposition("Filler fact number $it") }
        val invoice = proposition("The invoice was paid")
        val paraphrase = proposition("Payment for the invoice went through")
        val employer = proposition("Alice works at Acme", confidence = 0.6, resolvedId = "alice")
        val later = proposition("Alice works at Acme Corp", confidence = 0.3, resolvedId = "alice")
        val vectors = mapOf(
            invoice.text to floatArrayOf(1f, 0f, 0f),
            paraphrase.text to floatArrayOf(0.98f, 0.2f, 0f),
        )
        val service = mock<EmbeddingService>()
        var batches = 0
        whenever(service.embed(any<List<String>>())).thenAnswer {
            if (batches++ > 0) throw IllegalStateException("embedding model unavailable")
            it.getArgument<List<String>>(0).map { text -> vectors[text] ?: floatArrayOf(0f, 0f, 1f) }
        }
        whenever(service.embed(any<String>())).thenThrow(IllegalStateException("embedding model unavailable"))

        // Session texts come first, so the first batch is the 63 session texts and the invoice; the employer is alone in the second.
        val result = DefaultMemoryConsolidator(embeddingService = service).consolidate(
            listOf(paraphrase) + filler + listOf(later),
            listOf(invoice, employer),
        )

        assertEquals(listOf(invoice.id), result.reinforced.map { it.id }.distinct())
        assertEquals(listOf(employer, later), result.merged.single().sources)
        // The failed batch is retried one text at a time, and the retry fails too.
        verify(service, atMost(1)).embed(any<String>())
    }

    @Test
    fun `a text repeated within one batch is embedded once`() {
        val stored = proposition("The invoice was paid")
        val session = listOf(proposition("The invoice was paid"), proposition("The invoice was paid"))
        val service = embeddings()

        DefaultMemoryConsolidator(embeddingService = service).consolidate(session, listOf(stored))

        val captor = argumentCaptor<List<String>>()
        verify(service).embed(captor.capture())
        assertEquals(listOf("The invoice was paid"), captor.firstValue)
    }

    @Test
    fun `a blank text is not sent to the embedding service`() {
        // Embedding services commonly reject an empty input, which would fail the whole batch.
        val stored = proposition("The invoice was paid")
        val session = listOf(proposition(""), proposition("Payment for the invoice went through"))
        val vectors = mapOf(
            stored.text to floatArrayOf(1f, 0f, 0f),
            session[1].text to floatArrayOf(0.98f, 0.2f, 0f),
        )
        val service = mock<EmbeddingService>()
        whenever(service.embed(any<String>())).thenAnswer {
            vectors[it.getArgument<String>(0)] ?: throw IllegalArgumentException("input must not be empty")
        }
        whenever(service.embed(any<List<String>>())).thenAnswer {
            it.getArgument<List<String>>(0).map { text -> vectors[text] ?: throw IllegalArgumentException("input must not be empty") }
        }

        val result = DefaultMemoryConsolidator(embeddingService = service).consolidate(session, listOf(stored))

        assertEquals(listOf(stored.id), result.reinforced.map { it.id })
        verify(service, times(1)).embed(any<List<String>>())
        verify(service, never()).embed(any<String>())
    }
}
