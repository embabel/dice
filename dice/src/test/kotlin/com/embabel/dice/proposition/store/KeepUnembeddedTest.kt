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
import com.embabel.common.ai.model.EmbeddingService
import com.embabel.common.core.types.TextSimilaritySearchRequest
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.PropositionQuery
import com.embabel.dice.proposition.PropositionReembedIncompleteException
import com.embabel.dice.proposition.PropositionReembedReport
import com.embabel.dice.proposition.PropositionRepository
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.nio.file.Path
import java.util.Collections

/**
 * A store built with `keepUnembedded` keeps a proposition whose embed failed, without a vector, and
 * `embedMissing` embeds it later. Without the flag the save still throws. The in-memory and JSON
 * stores run the same cases.
 */
abstract class KeepUnembeddedCases {

    private val context = ContextId("keep-unembedded")

    /** While true, the embedder refuses every text, as a model server with no model loaded does. */
    @Volatile
    protected var down = false

    /** Every text the embedder was asked for, refused or not. */
    protected val asked: MutableList<String> = Collections.synchronizedList(mutableListOf())

    protected val embeddingService: EmbeddingService = mock<EmbeddingService>().also { service ->
        whenever(service.embed(any<String>())).thenAnswer { invocation ->
            val text = invocation.getArgument<String>(0)
            asked += text
            if (down) throw ModelNotLoaded(text)
            floatArrayOf(1f, 0f, 0f)
        }
    }

    private class ModelNotLoaded(text: String) : RuntimeException("no model loaded to embed '$text'")

    /** A store over [embeddingService]. */
    protected abstract fun repository(keepUnembedded: Boolean): PropositionRepository

    private fun proposition(text: String) =
        Proposition(contextId = context, text = text, mentions = emptyList(), confidence = 0.9)

    private fun PropositionRepository.vectorHits(): Set<String> =
        findSimilar(TextSimilaritySearchRequest(query = "anything", similarityThreshold = 0.0, topK = 100))
            .map { it.id }.toSet()

    @Test
    fun `without the flag a save whose embed fails throws and stores nothing`() {
        val repo = repository(keepUnembedded = false)
        down = true

        assertThrows<ModelNotLoaded> { repo.save(proposition("lost without the flag")) }
        assertEquals(0, repo.count())
    }

    @Test
    fun `with the flag an Error from the embedder still propagates and stores nothing`() {
        val repo = repository(keepUnembedded = true)
        whenever(embeddingService.embed(any<String>())).thenThrow(StackOverflowError())

        assertThrows<StackOverflowError> { repo.save(proposition("not an embedding failure")) }
        assertEquals(0, repo.count())
    }

    @Test
    fun `with the flag a save whose embed fails keeps the proposition without a vector`() {
        val repo = repository(keepUnembedded = true)
        val embedded = repo.save(proposition("embedded while the model was loaded"))
        down = true

        val waiting = repo.save(proposition("saved while no model is loaded"))
        down = false

        assertEquals(waiting, repo.findById(waiting.id))
        assertEquals(setOf(embedded.id, waiting.id), repo.query(PropositionQuery.forContextId(context)).map { it.id }.toSet())
        assertEquals(setOf(embedded.id), repo.vectorHits(), "vector search returns only the proposition with a vector")
    }

    @Test
    fun `a failed embed of new text drops the old vector and the same text keeps its own`() {
        val repo = repository(keepUnembedded = true)
        val rewritten = repo.save(proposition("first wording"))
        val touched = repo.save(proposition("unchanged wording"))
        down = true

        repo.save(rewritten.copy(text = "second wording"))
        repo.save(touched.copy(confidence = 0.5))
        down = false

        assertEquals("second wording", repo.findById(rewritten.id)?.text)
        assertEquals(setOf(touched.id), repo.vectorHits(), "the vector of the old wording no longer answers")
        assertEquals(PropositionReembedReport(propositions = 1, indexRecreated = false), repo.embedMissing())
        assertEquals(setOf(rewritten.id, touched.id), repo.vectorHits())
    }

    @Test
    fun `embedMissing embeds only the propositions with no vector, and a second call does nothing`() {
        val repo = repository(keepUnembedded = true)
        val embedded = repo.save(proposition("already embedded"))
        down = true
        val first = repo.save(proposition("first waiting"))
        val second = repo.save(proposition("second waiting"))
        down = false
        asked.clear()

        val report = repo.embedMissing()

        assertEquals(PropositionReembedReport(propositions = 2, indexRecreated = false), report)
        assertEquals(setOf(first.text, second.text), asked.toSet(), "the embedded proposition is not embedded again")
        assertEquals(setOf(embedded.id, first.id, second.id), repo.vectorHits())

        asked.clear()
        assertEquals(PropositionReembedReport(propositions = 0, indexRecreated = false), repo.embedMissing())
        assertTrue(asked.isEmpty(), "nothing waits, so the embedder is not called: $asked")
    }

    @Test
    fun `embedMissing names what still waits when the model is still down, and a later call embeds it`() {
        val repo = repository(keepUnembedded = true)
        down = true
        val waiting = repo.save(proposition("waits for the model"))

        val thrown = assertThrows<PropositionReembedIncompleteException> { repo.embedMissing() }

        assertEquals(listOf(waiting.id), thrown.failedPropositionIds)
        assertEquals(0, thrown.reembedded)
        assertFalse(thrown.report.indexRecreated)
        assertTrue(thrown.cause is ModelNotLoaded)

        down = false
        assertTrue(repo.vectorHits().isEmpty(), "it still waits")
        assertEquals(1, repo.embedMissing().propositions)
        assertEquals(setOf(waiting.id), repo.vectorHits())
    }

    @Test
    fun `reembedAll with the model down reports what it could not embed, rather than keeping it unembedded`() {
        val repo = repository(keepUnembedded = true)
        val embedded = repo.save(proposition("embedded before the model went away"))
        down = true

        val thrown = assertThrows<PropositionReembedIncompleteException> { repo.reembedAll() }

        assertEquals(listOf(embedded.id), thrown.failedPropositionIds)
        assertEquals(0, thrown.reembedded)
        down = false
        assertEquals(setOf(embedded.id), repo.vectorHits(), "the vector it had still answers")
    }
}

class InMemoryKeepUnembeddedTest : KeepUnembeddedCases() {
    override fun repository(keepUnembedded: Boolean): PropositionRepository =
        InMemoryPropositionRepository(embeddingService, keepUnembedded)

    @Test
    fun `embedMissing without an embedder embeds nothing`() {
        val repo = InMemoryPropositionRepository(keepUnembedded = true)
        repo.save(Proposition(contextId = ContextId("none"), text = "no embedder", mentions = emptyList(), confidence = 0.9))

        assertEquals(PropositionReembedReport(propositions = 0, indexRecreated = false), repo.embedMissing())
    }
}

class JsonFileKeepUnembeddedTest : KeepUnembeddedCases() {

    @TempDir
    lateinit var tempDir: Path

    private val file: Path get() = tempDir.resolve("propositions.json")

    override fun repository(keepUnembedded: Boolean): PropositionRepository =
        JsonFilePropositionRepository(file, embeddingService, keepUnembedded)

    @Test
    fun `a proposition kept without a vector is written to the file`() {
        val repo = repository(keepUnembedded = true)
        whenever(embeddingService.embed(any<String>())).thenThrow(IllegalStateException("no model loaded"))

        val kept = repo.save(Proposition(contextId = ContextId("file"), text = "kept on disk", mentions = emptyList(), confidence = 0.9))

        assertEquals(kept, JsonFilePropositionRepository(file).findById(kept.id))
    }

    @Test
    fun `a failed flush after a failed embed puts the old text and its vector back`() {
        val repo = repository(keepUnembedded = true)
        val saved = repo.save(Proposition(contextId = ContextId("file"), text = "first wording", mentions = emptyList(), confidence = 0.9))
        // A non-empty directory where the file was: the atomic move over it fails, so the flush does.
        java.nio.file.Files.delete(file)
        java.nio.file.Files.createDirectories(file.resolve("blocker"))
        down = true

        assertThrows<java.io.IOException> { repo.save(saved.copy(text = "second wording")) }
        down = false

        assertEquals("first wording", repo.findById(saved.id)?.text)
        assertEquals(
            setOf(saved.id),
            repo.findSimilar(TextSimilaritySearchRequest(query = "anything", similarityThreshold = 0.0, topK = 10)).map { it.id }.toSet(),
            "the vector of the restored text answers again",
        )
    }
}
