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
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.common.DiceMetadataKeys
import com.embabel.dice.evidence.Evidence
import com.embabel.dice.evidence.EvidenceConverter
import com.embabel.dice.proposition.PropositionStanding
import com.embabel.dice.proposition.StandingStage
import com.embabel.dice.proposition.PropositionStatus
import com.embabel.dice.proposition.store.InMemoryPropositionRepository
import com.embabel.dice.spi.ConflictType
import com.embabel.dice.temporal.TemporalMetadata
import com.embabel.common.textio.template.JinjaProperties
import com.embabel.common.textio.template.JinjavaTemplateRenderer
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.core.io.DefaultResourceLoader
import java.time.Instant

/** What revision does with a proposition's standing. */
class StandingRevisionTest {

    private val old = Instant.parse("2020-01-01T00:00:00Z")
    private val rule = ReinforcementRule(confidence = { e, _ -> e.confidence })

    private fun proposition(text: String, standing: PropositionStanding?, grounding: String) = Proposition(
        contextId = ContextId("ctx-1"),
        text = text,
        mentions = emptyList(),
        confidence = 0.9,
        grounding = listOf(grounding),
        created = old,
        contentRevised = old,
        metadataRevised = old,
        lastAccessed = old,
        standing = standing,
    )

    @Test
    fun `a reinforcement never changes a stored standing`() {
        val text = "Jonas Weber schlägt Malerbetrieb Nord vor."
        val proposed = proposition(text, PropositionStanding.PROPOSED, "c1")
        assertThat(reinforce(proposed, proposition(text, PropositionStanding.AGREED, "c2"), rule).standing)
            .isEqualTo(PropositionStanding.PROPOSED)
        assertThat(reinforce(proposed, proposition(text, null, "c2"), rule).standing)
            .isEqualTo(PropositionStanding.PROPOSED)
        assertThat(reinforce(proposition(text, null, "c1"), proposition(text, PropositionStanding.PROPOSED, "c2"), rule).standing)
            .isNull()
    }

    @Test
    fun `the classifier is shown each standing said, and nothing when none is`() {
        val model = slot<Map<String, Any>>()
        val creating = mockk<PromptRunner.Creating<ClassificationResponse>>()
        every { creating.fromTemplate(any(), capture(model)) } returns ClassificationResponse()
        val runner = mockk<PromptRunner>()
        every { runner.withId(any()) } returns runner
        every { runner.creating(ClassificationResponse::class.java) } returns creating
        val ai = mockk<Ai>()
        every { ai.withLlm(any<LlmOptions>()) } returns runner
        val reviser = LlmPropositionReviser(llmOptions = LlmOptions(), ai = ai)
        val agreed = proposition("Jonas Weber wählt Malerbetrieb Nord.", PropositionStanding.AGREED, "c1")

        reviser.classify(proposition("Jonas Weber schlägt Malerbetrieb Nord vor.", PropositionStanding.PROPOSED, "c2"), listOf(agreed))
        assertThat((model.captured["newProposition"] as Map<*, *>)["standing"]).isEqualTo("proposed")
        assertThat((model.captured["newProposition"] as Map<*, *>)["reasoning"]).isEqualTo("N/A")
        assertThat(((model.captured["candidates"] as List<*>).single() as Map<*, *>)["standing"]).isEqualTo("agreed")
        assertThat(model.captured["standings"]).isEqualTo(MAIL_GUIDE)

        val unsaid = proposition("Lea wohnt in Bremen.", null, "c4")
        reviser.classify(proposition("Lea wohnt in Hamburg.", null, "c3"), listOf(unsaid))
        assertThat(model.captured).doesNotContainKey("standings")
        assertThat((model.captured["newProposition"] as Map<*, *>).containsKey("standing")).isFalse()
        assertThat(((model.captured["candidates"] as List<*>).single() as Map<*, *>).containsKey("standing")).isFalse()
    }

    @Test
    fun `the classifier is told the stage of each of an application's words it is shown`() {
        val model = slot<Map<String, Any>>()
        val creating = mockk<PromptRunner.Creating<ClassificationResponse>>()
        every { creating.fromTemplate(any(), capture(model)) } returns ClassificationResponse()
        val runner = mockk<PromptRunner>()
        every { runner.withId(any()) } returns runner
        every { runner.creating(ClassificationResponse::class.java) } returns creating
        val ai = mockk<Ai>()
        every { ai.withLlm(any<LlmOptions>()) } returns runner
        val suspected = PropositionStanding("suspected", StandingStage.OPEN)
        val ruledOut = PropositionStanding("ruled out", StandingStage.REJECTED)

        LlmPropositionReviser(llmOptions = LlmOptions(), ai = ai)
            .classify(proposition("Lyme disease", ruledOut, "c2"), listOf(proposition("Lyme disease", suspected, "c1")))

        val guide = model.captured["standings"] as String
        assertThat(guide).startsWith("STANDINGS: A \"Standing\" line says where a statement stands: ruled_out (rejected), suspected (open).")
        assertThat(guide).contains("The same claim at another stage (open, then settled or rejected; settled, then withdrawn) is IDENTICAL")
            .contains("A related but different claim (another person, amount or thing) is SIMILAR or UNRELATED")
            .contains("CONTRADICTORY").doesNotContain("is SIMILAR;")
        assertThat((model.captured["newProposition"] as Map<*, *>)["standing"]).isEqualTo("ruled_out")
    }

    private val reviser = LlmPropositionReviser(llmOptions = LlmOptions(), ai = mockk())

    private fun stored(standing: PropositionStanding?, pinned: Boolean = false): Pair<InMemoryPropositionRepository, Proposition> {
        val repository = InMemoryPropositionRepository()
        val p = repository.save(proposition(TEXT, standing, "c1").copy(pinned = pinned))
        return repository to p
    }

    private fun incoming(standing: PropositionStanding?, observedAt: Instant? = null) =
        proposition(TEXT, standing, "c2").let { p -> observedAt?.let { p.withTemporal(TemporalMetadata(observedAt = it)) } ?: p }

    @Test
    fun `a different standing is stored as its own proposition, left open by default`() {
        val (repository, proposed) = stored(PropositionStanding.PROPOSED)
        val result = reviser.revise(incoming(PropositionStanding.AGREED), repository) as RevisionResult.Contradicted

        assertThat(result.conflictType).isEqualTo(ConflictType.Contradiction)
        assertThat(result.original).isEqualTo(proposed)
        assertThat(result.new.standing).isEqualTo(PropositionStanding.AGREED)
        assertThat(result.new.status).isEqualTo(PropositionStatus.ACTIVE)
        assertThat(result.new.temporal?.contradicts).containsExactly(proposed.id)
        assertThat(result.new.metadata[DiceMetadataKeys.RESOLVED_BY]).isEqualTo("open")
        assertThat(EvidenceConverter.create().fromContradiction(result)).isInstanceOf(Evidence.Conflicting::class.java)
    }

    @Test
    fun `newest-by-date supersedes the stored proposition, keeping its standing and confidence`() {
        val (repository, proposed) = stored(PropositionStanding.PROPOSED)
        val result = reviser.withStandingResolver(StandingChangeResolver.NEWEST)
            .revise(incoming(PropositionStanding.AGREED), repository) as RevisionResult.Contradicted

        assertThat(result.conflictType).isEqualTo(ConflictType.WorldProgression)
        assertThat(result.original.status).isEqualTo(PropositionStatus.SUPERSEDED)
        assertThat(result.original.standing).isEqualTo(PropositionStanding.PROPOSED)
        assertThat(result.original.confidence).isEqualTo(proposed.confidence)
        assertThat(result.new.temporal?.supersedes).containsExactly(proposed.id)
        assertThat(result.new.metadata[DiceMetadataKeys.RESOLVED_BY]).isEqualTo("newest: incoming is not older than stored")
        val evidence = EvidenceConverter.create().fromContradiction(result) as Evidence.Superseded
        assertThat(evidence.current.citation.propositionId).isEqualTo(result.new.id)
    }

    @Test
    fun `an older statement read late is kept as superseded by the stored one`() {
        val (repository, proposed) = stored(PropositionStanding.AGREED)
        val result = reviser.withStandingResolver(StandingChangeResolver.NEWEST)
            .revise(incoming(PropositionStanding.PROPOSED, observedAt = old.minusSeconds(3600)), repository) as RevisionResult.Contradicted

        assertThat(result.new.status).isEqualTo(PropositionStatus.SUPERSEDED)
        assertThat(result.original.status).isEqualTo(PropositionStatus.ACTIVE)
        assertThat(result.original.standing).isEqualTo(PropositionStanding.AGREED)
        assertThat(result.original.temporal?.supersedes).containsExactly(result.new.id)
        val evidence = EvidenceConverter.create().fromContradiction(result) as Evidence.Superseded
        assertThat(evidence.current.citation.propositionId).isEqualTo(proposed.id)
        assertThat(evidence.previous.single().citation.propositionId).isEqualTo(result.new.id)
    }

    @Test
    fun `a pinned stored proposition is never superseded by a standing change`() {
        val (repository, pinned) = stored(PropositionStanding.PROPOSED, pinned = true)
        val result = reviser.withStandingResolver(StandingChangeResolver.NEWEST)
            .revise(incoming(PropositionStanding.AGREED), repository) as RevisionResult.Contradicted

        assertThat(result.original).isEqualTo(pinned)
        assertThat(result.new.temporal?.contradicts).containsExactly(pinned.id)
        assertThat(result.new.metadata[DiceMetadataKeys.RESOLVED_BY] as String).endsWith("; stored is pinned")
    }

    @Test
    fun `the same standing, or none said, still reinforces, and the stored standing stays`() {
        val (repository, proposed) = stored(PropositionStanding.PROPOSED)
        val same = reviser.revise(incoming(PropositionStanding.PROPOSED), repository) as RevisionResult.Merged
        assertThat(same.revised.standing).isEqualTo(PropositionStanding.PROPOSED)
        assertThat(same.revised.reinforceCount).isEqualTo(proposed.reinforceCount + 1)
        val unsaid = reviser.revise(incoming(null), repository) as RevisionResult.Merged
        assertThat(unsaid.revised.standing).isEqualTo(PropositionStanding.PROPOSED)
    }

    @Test
    fun `a standing said where none was stored is a standing change too`() {
        val (repository, _) = stored(null)
        assertThat(reviser.revise(incoming(PropositionStanding.PROPOSED), repository))
            .isInstanceOf(RevisionResult.Contradicted::class.java)
    }

    @Test
    fun `a SIMILAR match with another standing is a different claim, with no link and no reinforcement`() {
        val stored = proposition(TEXT, PropositionStanding.PROPOSED, "c1")
        val declined = proposition("Jonas Weber lehnt Malerbetrieb Nord ab.", PropositionStanding.DECLINED, "c2")
        val result = reviser.classifiedToResult(
            declined,
            listOf(ClassifiedProposition(stored, PropositionRelation.SIMILAR, 0.9)),
            InMemoryPropositionRepository(),
        ) as RevisionResult.New
        assertThat(result.proposition.temporal).isNull()
        assertThat(result.proposition.metadata).doesNotContainKey(DiceMetadataKeys.RESOLVED_BY)
    }

    @Test
    fun `an IDENTICAL match in other words with another standing is a standing change`() {
        val stored = proposition(TEXT, PropositionStanding.PROPOSED, "c1")
        val agreed = proposition("Jonas Weber nimmt Malerbetrieb Nord.", PropositionStanding.AGREED, "c2")
        val result = reviser.withStandingResolver(StandingChangeResolver.NEWEST).classifiedToResult(
            agreed,
            listOf(ClassifiedProposition(stored, PropositionRelation.IDENTICAL, 0.95)),
            InMemoryPropositionRepository(),
        ) as RevisionResult.Contradicted
        assertThat(result.original.status).isEqualTo(PropositionStatus.SUPERSEDED)
        assertThat(result.new.temporal?.supersedes).containsExactly(stored.id)
    }

    @Test
    fun `a SIMILAR match with another standing still lets one of the incoming standing be reinforced`() {
        val fact = proposition("You can drive, room for four.", PropositionStanding.FACT, "c1")
        val asked = proposition("You ask Ada to book a table.", PropositionStanding.ASKED, "c3")
        val result = reviser.classifiedToResult(
            proposition("You ask Ada to book for three.", PropositionStanding.ASKED, "c2"),
            listOf(
                ClassifiedProposition(fact, PropositionRelation.SIMILAR, 0.8),
                ClassifiedProposition(asked, PropositionRelation.SIMILAR, 0.75),
            ),
            InMemoryPropositionRepository(),
        ) as RevisionResult.Reinforced
        assertThat(result.original.id).isEqualTo(asked.id)
    }

    /** A classifier that calls every candidate SIMILAR at 0.75, as a small model does with loosely related claims. */
    private fun similarAi(): Ai {
        val creating = mockk<PromptRunner.Creating<ClassificationResponse>>()
        every { creating.fromTemplate(any(), any()) } returns ClassificationResponse(
            listOf(ClassificationItem(propositionId = "0", relation = "SIMILAR", similarity = 0.75, reasoning = "both about the trip")),
        )
        val runner = mockk<PromptRunner>()
        every { runner.withId(any()) } returns runner
        every { runner.creating(ClassificationResponse::class.java) } returns creating
        return mockk<Ai>().also { every { it.withLlm(any<LlmOptions>()) } returns runner }
    }

    /** Every text embeds to the same vector, so any two propositions score 1.0, above the auto-merge threshold. */
    private fun sameVectorRepository() = InMemoryPropositionRepository(
        mockk<EmbeddingService>().also { every { it.embed(any<String>()) } returns floatArrayOf(1f, 0f, 0f) },
    )

    @ParameterizedTest
    @ValueSource(strings = ["DEFAULT", "NEWEST"])
    fun `a loosely related claim in another standing never retires or links a stored fact`(resolver: String) {
        val repository = sameVectorRepository()
        val fact = repository.save(proposition("You can drive, room for four.", PropositionStanding.FACT, "c1"))
        val asked = proposition("You ask Ada to book for three.", PropositionStanding.ASKED, "c2")
            .copy(contentRevised = old.plusSeconds(60))
        val standingResolver = if (resolver == "NEWEST") StandingChangeResolver.NEWEST else StandingChangeResolver.DEFAULT

        // Auto-merge (embedding score 1.0, different words) and the SIMILAR classification both pass it by.
        val result = LlmPropositionReviser(llmOptions = LlmOptions(), ai = similarAi())
            .withStandingResolver(standingResolver)
            .revise(asked, repository) as RevisionResult.New

        assertThat(result.proposition.temporal).isNull()
        assertThat(result.proposition.standing).isEqualTo(PropositionStanding.ASKED)
        assertThat(repository.findById(fact.id)!!.status).isEqualTo(PropositionStatus.ACTIVE)
    }

    @Test
    fun `in a batch a loosely related claim in another standing never retires a stored fact`() {
        val repository = sameVectorRepository()
        val fact = repository.save(proposition("You can drive, room for four.", PropositionStanding.FACT, "c1"))
        val results = LlmPropositionReviser(llmOptions = LlmOptions(), ai = similarAi())
            .withStandingResolver(StandingChangeResolver.NEWEST)
            .reviseAll(listOf(proposition("You ask Ada to book for three.", PropositionStanding.ASKED, "c2")), repository)

        assertThat(results.single()).isInstanceOf(RevisionResult.New::class.java)
        assertThat(repository.findById(fact.id)!!.status).isEqualTo(PropositionStatus.ACTIVE)
    }

    /**
     * A classifier that calls candidate "0" [relation], one item at a time and in a batch of any size;
     * with [relation] null it answers nothing.
     */
    private fun classifierAi(relation: String?): Ai {
        val items = listOfNotNull(relation?.let { ClassificationItem(propositionId = "0", relation = it, similarity = 0.95, reasoning = "said") })
        val one = mockk<PromptRunner.Creating<ClassificationResponse>>()
        every { one.fromTemplate(any(), any()) } returns ClassificationResponse(items)
        val batch = mockk<PromptRunner.Creating<BatchClassificationResponse>>()
        every { batch.fromTemplate(any(), any()) } answers {
            val asked = secondArg<Map<String, Any>>()["items"] as List<*>
            BatchClassificationResponse(asked.indices.map { PropositionClassifications(it, items) })
        }
        val runner = mockk<PromptRunner>()
        every { runner.withId(any()) } returns runner
        every { runner.creating(ClassificationResponse::class.java) } returns one
        every { runner.creating(BatchClassificationResponse::class.java) } returns batch
        return mockk<Ai>().also { every { it.withLlm(any<LlmOptions>()) } returns runner }
    }

    @ParameterizedTest
    @ValueSource(strings = ["revise", "reviseAll"])
    fun `the same claim in other words at a later stage is linked, by revise and in a batch of several alike`(path: String) {
        val repository = sameVectorRepository()
        val proposed = repository.save(proposition(TEXT, PropositionStanding.PROPOSED, "c1"))
        val chose = proposition("Jonas Weber wählt Malerbetrieb Nord.", PropositionStanding.AGREED, "c2")
        val newest = LlmPropositionReviser(llmOptions = LlmOptions(), ai = classifierAi("IDENTICAL"))
            .withStandingResolver(StandingChangeResolver.NEWEST)

        // A score alone never links another standing in other words: the classifier's IDENTICAL does.
        // The batch has a second proposition that also needs the classifier, so it goes the batch-prompt way.
        val result = when (path) {
            "revise" -> newest.revise(chose, repository)
            else -> newest.reviseAll(listOf(chose, proposition("Ada bucht für drei.", PropositionStanding.ASKED, "c3")), repository).first()
        } as RevisionResult.Contradicted

        assertThat(result.original.id).isEqualTo(proposed.id)
        assertThat(result.original.status).isEqualTo(PropositionStatus.SUPERSEDED)
        assertThat(result.new.temporal?.supersedes).containsExactly(proposed.id)
        assertThat(result.new.text).isEqualTo(chose.text)
    }

    @ParameterizedTest
    @ValueSource(strings = ["revise", "reviseAll"])
    fun `another standing in other words with no answer from the classifier is kept as its own, unlinked`(path: String) {
        val repository = sameVectorRepository()
        val proposed = repository.save(proposition(TEXT, PropositionStanding.PROPOSED, "c1"))
        val chose = proposition("Jonas Weber wählt Malerbetrieb Nord.", PropositionStanding.AGREED, "c2")
        val newest = LlmPropositionReviser(llmOptions = LlmOptions(), ai = classifierAi(null))
            .withStandingResolver(StandingChangeResolver.NEWEST)

        // The embedding score is above auto-merge, yet with no IDENTICAL there is no chain.
        val result = when (path) {
            "revise" -> newest.revise(chose, repository)
            else -> newest.reviseAll(listOf(chose, proposition("Ada bucht für drei.", PropositionStanding.ASKED, "c3")), repository).first()
        } as RevisionResult.New

        assertThat(result.proposition.temporal).isNull()
        assertThat(repository.findById(proposed.id)!!.status).isEqualTo(PropositionStatus.ACTIVE)
    }

    @Test
    fun `of two open links the one with the incoming standing is reinforced`() {
        val repository = InMemoryPropositionRepository()
        repository.save(proposition(TEXT, PropositionStanding.PROPOSED, "c1"))
        val agreed = repository.save(proposition(TEXT, PropositionStanding.AGREED, "c3"))
        val result = reviser.revise(incoming(PropositionStanding.AGREED), repository) as RevisionResult.Merged
        assertThat(result.original.id).isEqualTo(agreed.id)
    }

    @Test
    fun `a batch keeps the same words said in two standings`() {
        val results = reviser.reviseAll(
            listOf(incoming(PropositionStanding.PROPOSED), incoming(PropositionStanding.AGREED), incoming(PropositionStanding.AGREED)),
            InMemoryPropositionRepository(),
        )
        assertThat(results).hasSize(2)
    }

    @Test
    fun `a pinned statement read late is never superseded by the stored one`() {
        val (repository, agreed) = stored(PropositionStanding.AGREED)
        val late = incoming(PropositionStanding.PROPOSED, observedAt = old.minusSeconds(3600)).copy(pinned = true)
        val result = reviser.withStandingResolver(StandingChangeResolver.NEWEST).revise(late, repository) as RevisionResult.Contradicted

        assertThat(result.new.status).isEqualTo(PropositionStatus.ACTIVE)
        assertThat(result.original).isEqualTo(agreed)
        assertThat(result.new.temporal?.contradicts).containsExactly(agreed.id)
        assertThat(result.new.metadata[DiceMetadataKeys.RESOLVED_BY] as String).endsWith("; incoming is pinned")
    }

    @Test
    fun `asked, agreed, done revised in turn leave done active, each superseding the one before`() {
        val repository = InMemoryPropositionRepository()
        val newest = reviser.withStandingResolver(StandingChangeResolver.NEWEST)
        val asked = repository.save(proposition(TEXT, PropositionStanding.ASKED, "c1"))
        val ids = mutableListOf(asked.id)
        for ((i, standing) in listOf(PropositionStanding.AGREED, PropositionStanding.DONE).withIndex()) {
            val next = proposition(TEXT, standing, "c${i + 2}").copy(contentRevised = old.plusSeconds(60L * (i + 1)))
            val result = newest.revise(next, repository) as RevisionResult.Contradicted
            assertThat(result.original.id).isEqualTo(ids.last())
            repository.save(result.original)
            repository.save(result.new)
            ids += result.new.id
        }
        val all = ids.map { repository.findById(it)!! }
        assertThat(all.map { it.status }).containsExactly(PropositionStatus.SUPERSEDED, PropositionStatus.SUPERSEDED, PropositionStatus.ACTIVE)
        assertThat(all[1].temporal?.supersedes).containsExactly(ids[0])
        assertThat(all[2].temporal?.supersedes).containsExactly(ids[1])
        assertThat(all.map { it.standing }).containsExactly(PropositionStanding.ASKED, PropositionStanding.AGREED, PropositionStanding.DONE)
    }

    @Test
    fun `asked, agreed, done in one batch are linked as a chain, not stored as three unlinked claims`() {
        val batch = listOf(PropositionStanding.ASKED, PropositionStanding.AGREED, PropositionStanding.DONE)
            .mapIndexed { i, s -> proposition(TEXT, s, "c$i").copy(contentRevised = old.plusSeconds(60L * i)) }
        val results = reviser.withStandingResolver(StandingChangeResolver.NEWEST)
            .reviseAll(batch, InMemoryPropositionRepository())

        assertThat(results[0]).isInstanceOf(RevisionResult.New::class.java)
        val agreed = results[1] as RevisionResult.Contradicted
        val done = results[2] as RevisionResult.Contradicted
        assertThat(agreed.original.id).isEqualTo(batch[0].id)
        assertThat(agreed.original.status).isEqualTo(PropositionStatus.SUPERSEDED)
        assertThat(agreed.new.temporal?.supersedes).containsExactly(batch[0].id)
        assertThat(done.original.id).isEqualTo(batch[1].id)
        assertThat(done.original.status).isEqualTo(PropositionStatus.SUPERSEDED)
        assertThat(done.new.temporal?.supersedes).containsExactly(batch[1].id)
        assertThat(done.new.status).isEqualTo(PropositionStatus.ACTIVE)
    }

    @Test
    fun `in a batch, the stored standing left holding is reinforced by its own standing, as revise does`() {
        val (repository, agreed) = stored(PropositionStanding.AGREED)
        val results = reviser.withStandingResolver(StandingChangeResolver.NEWEST).reviseAll(
            listOf(
                incoming(PropositionStanding.PROPOSED, observedAt = old.minusSeconds(3600)),
                incoming(PropositionStanding.AGREED),
                proposition(TEXT, PropositionStanding.DONE, "c3"),
            ),
            repository,
        )

        assertThat((results[0] as RevisionResult.Contradicted).original.id).isEqualTo(agreed.id)
        val again = results[1] as RevisionResult.Merged
        assertThat(again.original.id).isEqualTo(agreed.id)
        assertThat(again.revised.standing).isEqualTo(PropositionStanding.AGREED)
        // The next standing chains on the reinforced copy, so saving it keeps that evidence.
        val done = results[2] as RevisionResult.Contradicted
        assertThat(done.original.id).isEqualTo(agreed.id)
        assertThat(done.original.grounding).containsExactlyInAnyOrder("c1", "c2")
    }

    @Test
    fun `in a batch, a stored standing left open beside the batch's own is reinforced by its own standing, as revise does`() {
        val (repository, agreed) = stored(PropositionStanding.AGREED)
        val results = reviser.reviseAll(listOf(incoming(PropositionStanding.PROPOSED), incoming(PropositionStanding.AGREED)), repository)

        val proposed = results[0] as RevisionResult.Contradicted
        assertThat(proposed.new.status).isEqualTo(PropositionStatus.ACTIVE)
        val again = results[1] as RevisionResult.Merged
        assertThat(again.original.id).isEqualTo(agreed.id)
    }

    @Test
    fun `in a batch, the same words with no standing fold into the one said`() {
        val results = reviser.reviseAll(
            listOf(incoming(PropositionStanding.PROPOSED), incoming(null)),
            InMemoryPropositionRepository(),
        )
        assertThat(results).hasSize(2)
        val folded = results[1] as RevisionResult.Merged
        assertThat(folded.original.id).isEqualTo((results[0] as RevisionResult.New).proposition.id)
        assertThat(folded.revised.standing).isEqualTo(PropositionStanding.PROPOSED)
    }

    @Test
    fun `the classify prompts show standings only when one is said`() {
        val renderer = JinjavaTemplateRenderer(
            jinja = JinjaProperties(prefix = "classpath:/prompts/", suffix = ".jinja"),
            resourceLoader = DefaultResourceLoader(),
        )
        val unsaid = mapOf(
            "newProposition" to mapOf("text" to "Lea wohnt in Hamburg.", "confidence" to 0.9, "reasoning" to "N/A"),
            "candidates" to listOf(mapOf("id" to "0", "text" to "Lea wohnt in Bremen.", "confidence" to 0.8)),
        )
        val plain = renderer.renderLoadedTemplate("dice/classify_proposition", unsaid)
        assertThat(plain).doesNotContain("Standing").doesNotContain("STANDINGS")
            .contains("Reasoning: N/A\n\nEXISTING PROPOSITIONS:")
            .contains("    Confidence: 0.8\n\nFor each existing proposition")
        val said = renderer.renderLoadedTemplate(
            "dice/classify_proposition",
            mapOf(
                "newProposition" to (unsaid["newProposition"] as Map<*, *>) + ("standing" to "agreed"),
                "candidates" to listOf((unsaid["candidates"] as List<*>).single() as Map<*, *> + ("standing" to "proposed")),
                "standings" to MAIL_GUIDE,
            ),
        )
        assertThat(said).contains("Reasoning: N/A\nStanding: agreed\n").contains("    Standing: proposed\n").contains("STANDINGS:")
        // With mail's words, the prompts are as they were but for the guidance itself.
        val before = renderer.renderLoadedTemplate(
            "before/classify_proposition",
            mapOf(
                "newProposition" to (unsaid["newProposition"] as Map<*, *>) + ("standing" to "agreed"),
                "candidates" to listOf((unsaid["candidates"] as List<*>).single() as Map<*, *> + ("standing" to "proposed")),
                "standings" to true,
            ),
        )
        assertThat(said).isEqualTo(before.replace(BEFORE_MAIL_GUIDE, MAIL_GUIDE))
        assertThat(plain).isEqualTo(renderer.renderLoadedTemplate("before/classify_proposition", unsaid))
        val batch = renderer.renderLoadedTemplate("dice/classify_propositions_batch", mapOf("items" to listOf(unsaid)))
        assertThat(batch).doesNotContain("Standing").doesNotContain("STANDINGS")
        assertThat(batch).isEqualTo(renderer.renderLoadedTemplate("before/classify_propositions_batch", mapOf("items" to listOf(unsaid))))
    }

    private companion object {
        const val TEXT = "Jonas Weber schlägt Malerbetrieb Nord vor."
        const val MAIL_GUIDE = "STANDINGS: A \"Standing\" line says where a statement stands (asked, proposed, agreed, " +
            "declined, under_review, done, fact). The same claim at another stage (asked, proposed, agreed, done) is " +
            "IDENTICAL, even where its words change with the stage (\"Jonas proposes Nord\", then \"Jonas chose Nord\"): " +
            "set the standing aside. A related but different claim (another person, amount or thing) is SIMILAR or " +
            "UNRELATED as usual. Standings that cannot both hold for the same claim (agreed and declined) are CONTRADICTORY."

        /** Mail's guidance as the prompts had it before a later stage of the same claim was IDENTICAL. */
        const val BEFORE_MAIL_GUIDE = "STANDINGS: A \"Standing\" line says where a statement stands (asked, proposed, " +
            "agreed, declined, under_review, done, fact). Judge the claim and its standing together: the same matter at a " +
            "later stage (proposed, then agreed) is SIMILAR; standings that cannot both hold for the same matter (agreed " +
            "and declined) are CONTRADICTORY."
    }
}
