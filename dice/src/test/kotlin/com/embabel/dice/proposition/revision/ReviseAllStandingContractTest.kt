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
package com.embabel.dice.proposition.revision

import com.embabel.agent.api.common.Ai
import com.embabel.agent.api.common.PromptRunner
import com.embabel.agent.core.ContextId
import com.embabel.common.ai.model.EmbeddingService
import com.embabel.common.ai.model.LlmOptions
import com.embabel.common.core.types.SimilarityResult
import com.embabel.common.core.types.TextSimilaritySearchRequest
import com.embabel.dice.common.Resolutions
import com.embabel.dice.pipeline.ChunkPropositionResult
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.PropositionQuery
import com.embabel.dice.proposition.PropositionRepository
import com.embabel.dice.proposition.PropositionStanding
import com.embabel.dice.proposition.StandingVocabulary
import com.embabel.dice.proposition.SuggestedPropositions
import com.embabel.dice.proposition.store.InMemoryPropositionRepository
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.Random

/**
 * The contract of [LlmPropositionReviser.reviseAll] for standings, checked over a few hundred seeded
 * random cases: a batch leaves the store as [LlmPropositionReviser.revise] called on each proposition in
 * turn, each result saved before the next, does. The same propositions end `ACTIVE` or `SUPERSEDED`, with
 * the same standings, the same `temporal.supersedes` and `temporal.contradicts` links and the same
 * grounding in each holder.
 *
 * The two documented exceptions are built into the one-at-a-time side, so it is the contract and not a
 * second implementation:
 * - a batch's similarity searches (embedding and classifier) do not see the propositions the batch adds,
 *   which are not stored yet; only the same words (canonical text) find them. The one-at-a-time side
 *   searches a view that hides them. For standings this means a batch proposition in other words is
 *   never linked to one the same batch added: the classifier never sees the pair.
 * - the same words said again in the same standing (or with none after none) in one batch are dropped as
 *   duplicates before anything is revised, their grounding with them. The one-at-a-time side drops the
 *   same propositions.
 *
 * The world is small: two claims, each in a few wordings. Wordings with the same canonical text are the
 * same words; the others reach each other by embedding score and a fixed classifier table (IDENTICAL
 * within a claim, SIMILAR across). Standings are drawn from [StandingVocabulary.DEFAULT] and none said.
 */
class ReviseAllStandingContractTest {

    private val contextId = ContextId("ctx-contract")
    private val base = Instant.parse("2026-01-01T00:00:00Z")

    /** A wording: its text, the claim it says, and its embedding. */
    private data class Wording(val label: String, val text: String, val claim: String, val vector: FloatArray)

    private val wordings = listOf(
        Wording("a", "Jonas Weber schlägt Malerbetrieb Nord vor.", "nord", floatArrayOf(1f, 0f, 0f, 0f)),
        // The same canonical words as "a".
        Wording("a~", "jonas weber   schlägt Malerbetrieb Nord vor", "nord", floatArrayOf(1f, 0f, 0f, 0f)),
        // The same claim in other words, below auto-merge: the classifier calls it IDENTICAL.
        Wording("a2", "Jonas Weber wählt Malerbetrieb Nord.", "nord", floatArrayOf(0.9f, 0.43589f, 0f, 0f)),
        // The same claim, close enough to "a" (0.97) to auto-merge in one standing.
        Wording("a3", "Jonas Weber schlägt den Malerbetrieb Nord vor.", "nord", floatArrayOf(0.97f, 0f, 0.24310f, 0f)),
        // Another claim: SIMILAR to every "nord" wording.
        Wording("b", "Jonas Weber schlägt Malerbetrieb Süd vor.", "sued", floatArrayOf(0.8f, 0f, 0f, 0.6f)),
        Wording("b~", "Jonas Weber schlägt Malerbetrieb Süd vor!", "sued", floatArrayOf(0.8f, 0f, 0f, 0.6f)),
    )
    private val wordingByText = wordings.associateBy { it.text }
    private val standings: List<PropositionStanding?> = StandingVocabulary.DEFAULT.standings + null + null

    private val embedder = mockk<EmbeddingService>().also { e ->
        every { e.embed(any<String>()) } answers { wordingByText.getValue(firstArg()).vector }
    }

    /** IDENTICAL within a claim, SIMILAR (0.8) across claims, for each candidate shown. */
    private fun classify(newText: String, candidates: List<*>): List<ClassificationItem> {
        val claim = wordingByText.getValue(newText).claim
        return candidates.map { c ->
            val candidate = c as Map<*, *>
            val same = wordingByText.getValue(candidate["text"] as String).claim == claim
            ClassificationItem(
                propositionId = candidate["id"] as String,
                relation = if (same) "IDENTICAL" else "SIMILAR",
                similarity = if (same) 0.95 else 0.8,
                reasoning = "table",
            )
        }
    }

    /** A classifier answering by [classify], one proposition at a time and in a batch prompt alike. */
    private val ai: Ai = run {
        val one = mockk<PromptRunner.Creating<ClassificationResponse>>()
        every { one.fromTemplate(any(), any()) } answers {
            val model = secondArg<Map<String, Any>>()
            ClassificationResponse(classify((model["newProposition"] as Map<*, *>)["text"] as String, model["candidates"] as List<*>))
        }
        val batch = mockk<PromptRunner.Creating<BatchClassificationResponse>>()
        every { batch.fromTemplate(any(), any()) } answers {
            val items = secondArg<Map<String, Any>>()["items"] as List<*>
            BatchClassificationResponse(items.mapIndexed { i, item ->
                val m = item as Map<*, *>
                PropositionClassifications(i, classify((m["newProposition"] as Map<*, *>)["text"] as String, m["candidates"] as List<*>))
            })
        }
        val runner = mockk<PromptRunner>()
        every { runner.withId(any()) } returns runner
        every { runner.creating(ClassificationResponse::class.java) } returns one
        every { runner.creating(BatchClassificationResponse::class.java) } returns batch
        mockk<Ai>().also { every { it.withLlm(any<LlmOptions>()) } returns runner }
    }

    /** A view whose similarity searches do not see [hidden]: what a batch cannot find among its own. */
    private class HiddenFromSearch(
        private val delegate: PropositionRepository,
        private val hidden: Set<String>,
    ) : PropositionRepository by delegate {
        override fun findSimilarWithScores(
            textSimilaritySearchRequest: TextSimilaritySearchRequest,
        ): List<SimilarityResult<Proposition>> =
            delegate.findSimilarWithScores(textSimilaritySearchRequest).filter { it.match.id !in hidden }

        override fun findSimilarWithScores(
            textSimilaritySearchRequest: TextSimilaritySearchRequest,
            query: PropositionQuery,
        ): List<SimilarityResult<Proposition>> =
            delegate.findSimilarWithScores(textSimilaritySearchRequest, query).filter { it.match.id !in hidden }

        override fun findSimilar(textSimilaritySearchRequest: TextSimilaritySearchRequest): List<Proposition> =
            findSimilarWithScores(textSimilaritySearchRequest).map { it.match }
    }

    /** Saves [results] as the pipeline does. */
    private fun persist(results: List<RevisionResult>, repository: PropositionRepository) {
        ChunkPropositionResult.success(
            chunkId = "chunk",
            suggestedPropositions = SuggestedPropositions("chunk", emptyList()),
            entityResolutions = Resolutions(setOf("chunk"), emptyList()),
            propositions = emptyList(),
            revisionResults = results,
        ).revisedPropositionsToPersist.forEach { repository.save(it) }
    }

    private fun proposition(id: String, wording: Wording, standing: PropositionStanding?, minute: Long) = Proposition(
        id = id,
        contextId = contextId,
        text = wording.text,
        mentions = emptyList(),
        confidence = 0.8,
        grounding = listOf("g-$id"),
        created = base,
        contentRevised = base.plusSeconds(60 * minute),
        metadataRevised = base,
        lastAccessed = base,
        standing = standing,
    )

    /** The batch's own dedup: the same words in a standing already said, or none after none. */
    private fun dedup(batch: List<Proposition>): List<Proposition> {
        val seen = mutableSetOf<Pair<String, String>>()
        return batch.filter { seen.add(canonicalPropositionText(it.text) to PropositionStanding.keyOf(it.standing)) }
    }

    private class Case(
        val seed: Long,
        val resolver: String,
        val stored: List<Proposition>,
        val pinned: Set<String>,
        val batch: List<Proposition>,
        val wordingOf: Map<String, String>,
    ) {
        fun describe(p: Proposition) = "${p.id}(${wordingOf[p.text]}, ${p.standing?.name ?: "-"}, t${p.contentRevised.epochSecond / 60 % 1000})"
        override fun toString() =
            "seed=$seed resolver=$resolver\n  stored, revised in turn: ${stored.joinToString { describe(it) }}\n" +
                "  pinned: $pinned\n  batch: ${batch.joinToString { describe(it) }}"
    }

    private fun caseFor(seed: Long): Case {
        val random = Random(seed)
        val resolver = if (random.nextBoolean()) "NEWEST" else "DEFAULT"
        fun draw(id: String) = proposition(
            id,
            wordings[random.nextInt(wordings.size)],
            standings[random.nextInt(standings.size)],
            random.nextInt(6).toLong(),
        )
        val stored = (0 until random.nextInt(4)).map { draw("S$it") }
        val pinned = stored.filter { random.nextInt(4) == 0 }.map { it.id }.toSet()
        val batch = (0 until 2 + random.nextInt(4)).map { draw("B$it") }
        return Case(seed, resolver, stored, pinned, batch, wordings.associate { it.text to it.label })
    }

    private fun reviser(resolver: String) = LlmPropositionReviser(llmOptions = LlmOptions(), ai = ai)
        .withTopK(20)
        .withStandingResolver(if (resolver == "NEWEST") StandingChangeResolver.NEWEST else StandingChangeResolver.DEFAULT)

    /** A store holding [case]'s stored propositions, each revised in turn and saved, then the pins. */
    private fun storeFor(case: Case): InMemoryPropositionRepository {
        val repository = InMemoryPropositionRepository(embedder)
        val reviser = reviser(case.resolver)
        for (p in case.stored) persist(listOf(reviser.revise(p, repository)), repository)
        for (id in case.pinned) repository.findById(id)?.let { repository.save(it.withPinned(true)) }
        return repository
    }

    /** What the contract compares of each proposition. */
    private fun state(repository: PropositionRepository): Map<String, String> =
        repository.findAll().associate { p ->
            p.id to listOf(
                p.status.name,
                p.standing?.name ?: "-",
                "supersedes=${p.temporal?.supersedes.orEmpty().sorted()}",
                "contradicts=${p.temporal?.contradicts.orEmpty().sorted()}",
                "grounding=${p.grounding.sorted()}",
            ).joinToString(" ")
        }.toSortedMap()

    private fun diff(expected: Map<String, String>, actual: Map<String, String>): String =
        (expected.keys + actual.keys).sorted().mapNotNull { id ->
            val e = expected[id]
            val a = actual[id]
            if (e == a) null else "  $id\n    one at a time: ${e ?: "(absent)"}\n    batch:         ${a ?: "(absent)"}"
        }.joinToString("\n")

    /** The failure for [seed], or null when both paths agree. */
    private fun check(seed: Long): String? {
        val case = caseFor(seed)
        val reviser = reviser(case.resolver)

        val inTurn = storeFor(case)
        val hidden = HiddenFromSearch(inTurn, case.batch.map { it.id }.toSet())
        for (p in dedup(case.batch)) persist(listOf(reviser.revise(p, hidden)), inTurn)

        val batched = storeFor(case)
        persist(reviser.reviseAll(case.batch, batched), batched)

        val expected = state(inTurn)
        val actual = state(batched)
        return if (expected == actual) null else "$case\n${diff(expected, actual)}"
    }

    @Test
    fun `a batch leaves standings as revise does, one proposition at a time`() {
        val failures = (1L..400L).mapNotNull { check(it) }
        assertTrue(failures.isEmpty()) {
            "${failures.size} of 400 cases differ. First ${minOf(3, failures.size)}:\n" + failures.take(3).joinToString("\n\n")
        }
    }
}
