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
package com.embabel.dice.operations.abstraction

import com.embabel.agent.api.common.Ai
import com.embabel.agent.api.common.PromptRunner
import com.embabel.agent.core.ContextId
import com.embabel.common.ai.model.LlmOptions
import com.embabel.common.textio.template.JinjaProperties
import com.embabel.common.textio.template.JinjavaTemplateRenderer
import com.embabel.dice.operations.PropositionGroup
import com.embabel.dice.operations.consolidation.AbstractionPass
import com.embabel.dice.operations.consolidation.ConsolidationPassResult
import com.embabel.dice.proposition.EntityMention
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.PropositionStanding
import com.embabel.dice.proposition.PropositionStatus
import com.embabel.dice.proposition.store.InMemoryPropositionRepository
import com.embabel.dice.projection.memory.DefaultMemoryMaintenanceOrchestrator
import com.embabel.dice.temporal.TemporalMetadata
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.core.io.DefaultResourceLoader

/**
 * What abstraction does with standings: a proposition in an open chain waits until the chain is
 * settled, the prompt shows each standing said, and an abstraction says a standing only when every
 * source says the same one.
 */
class AbstractionStandingTest {

    private val contextId = ContextId("abstraction-standing")

    private fun proposition(
        id: String,
        standing: PropositionStanding? = null,
        text: String = "Jonas Weber mentions $id",
        status: PropositionStatus = PropositionStatus.ACTIVE,
        temporal: TemporalMetadata? = null,
    ) = Proposition(
        id = id,
        contextId = contextId,
        text = text,
        mentions = listOf(EntityMention(span = "Jonas", type = "Person", resolvedId = "jonas")),
        confidence = 0.8,
        decay = 0.1,
        status = status,
        standing = standing,
        temporal = temporal,
    )

    // ---- The pass ----

    private class Recording : PropositionAbstractor {
        val groups = mutableListOf<PropositionGroup>()
        override fun abstract(group: PropositionGroup, targetCount: Int): List<Proposition> {
            groups += group
            return listOf(
                Proposition(
                    contextId = group.propositions.first().contextId,
                    text = "abstract",
                    mentions = emptyList(),
                    confidence = 0.7,
                    level = 1,
                    sourceIds = group.propositions.map { it.id },
                ),
            )
        }
    }

    @Test
    fun `propositions in an open chain are left out of abstraction until it is settled`() {
        val proposed = proposition("proposed", PropositionStanding.PROPOSED, text = TEXT)
        val agreed = proposition("agreed", PropositionStanding.AGREED, text = TEXT, temporal = TemporalMetadata(contradicts = listOf("proposed")))
        val others = (1..3).map { proposition("p$it") }
        val unsaid = proposition("unsaid", text = TEXT)
        val abstractor = Recording()

        val result = AbstractionPass(abstractor, abstractionThreshold = 3).run(contextId, listOf(proposed, agreed, unsaid) + others)

        assertThat(abstractor.groups.single().propositions.map { it.id }).containsExactlyInAnyOrder("p1", "p2", "p3", "unsaid")
        val saved = (result as ConsolidationPassResult.Changed).propositionsToSave
        assertThat(saved.map { it.id }).doesNotContain("proposed", "agreed")
    }

    @Test
    fun `a proposition linked to a live one by a standing change waits too, whatever its words`() {
        val asked = proposition("asked", PropositionStanding.ASKED, text = "Lea fragt nach Dienstag")
        val declined = proposition(
            "declined", PropositionStanding.DECLINED, text = "Lea lehnt Dienstag ab",
            temporal = TemporalMetadata(contradicts = listOf("asked")),
        )
        val others = (1..3).map { proposition("p$it") }
        val abstractor = Recording()

        AbstractionPass(abstractor, abstractionThreshold = 3).run(contextId, listOf(asked, declined) + others)

        assertThat(abstractor.groups.single().propositions.map { it.id }).containsExactlyInAnyOrder("p1", "p2", "p3")
    }

    @Test
    fun `once a chain is settled, the proposition left holding is abstracted`() {
        val proposed = proposition("proposed", PropositionStanding.PROPOSED, text = TEXT, status = PropositionStatus.SUPERSEDED)
        val agreed = proposition("agreed", PropositionStanding.AGREED, text = TEXT, temporal = TemporalMetadata(supersedes = listOf("proposed")))
        val others = (1..2).map { proposition("p$it") }
        val abstractor = Recording()

        AbstractionPass(abstractor, abstractionThreshold = 3).run(contextId, listOf(proposed, agreed) + others)

        assertThat(abstractor.groups.single().propositions.map { it.id }).containsExactlyInAnyOrder("agreed", "p1", "p2")
    }

    @Test
    fun `maintenance leaves out a side of an open chain whose other side mentions another entity`() {
        // Each entity's group is abstracted on its own, so the chain is judged over the whole context.
        val asked = proposition("asked", PropositionStanding.ASKED, text = "Lea fragt nach Dienstag")
            .copy(mentions = listOf(EntityMention(span = "Lea", type = "Person", resolvedId = "lea")))
        val declined = proposition(
            "declined", PropositionStanding.DECLINED, text = "Jonas lehnt Dienstag ab",
            temporal = TemporalMetadata(contradicts = listOf("asked")),
        )
        val others = (1..2).map { proposition("p$it") }
        val repository = InMemoryPropositionRepository()
        repository.saveAll(listOf(asked, declined) + others)
        val abstractor = Recording()

        DefaultMemoryMaintenanceOrchestrator(
            repository = repository,
            consolidator = mockk(relaxed = true),
            abstractor = abstractor,
            abstractionThreshold = 2,
        ).maintain(contextId, emptyList())

        assertThat(abstractor.groups.map { g -> g.propositions.map { it.id } }).containsExactly(listOf("p1", "p2"))
        assertThat(repository.findById("declined")?.status).isEqualTo(PropositionStatus.ACTIVE)
    }

    // ---- The abstractor ----

    private fun abstractor(response: AbstractionResponse, model: io.mockk.CapturingSlot<Map<String, Any>>): LlmPropositionAbstractor {
        val creating = mockk<PromptRunner.Creating<AbstractionResponse>>()
        every { creating.fromTemplate(any(), capture(model)) } returns response
        val runner = mockk<PromptRunner>()
        every { runner.withId(any()) } returns runner
        every { runner.creating(AbstractionResponse::class.java) } returns creating
        val ai = mockk<Ai>()
        every { ai.withLlm(any<LlmOptions>()) } returns runner
        return LlmPropositionAbstractor(llmOptions = LlmOptions(), ai = ai)
    }

    @Test
    fun `the abstractor shows each standing said, and an abstraction says one only when all its sources do`() {
        val model = slot<Map<String, Any>>()
        val sources = listOf(
            proposition("a1", PropositionStanding.AGREED),
            proposition("a2", PropositionStanding.AGREED),
            proposition("u", null),
            proposition("p", PropositionStanding.PROPOSED),
        )
        val response = AbstractionResponse(
            listOf(
                AbstractionItem("both agreed", 0.8, "r", listOf(0, 1)),
                AbstractionItem("agreed and unsaid", 0.8, "r", listOf(0, 2)),
                AbstractionItem("agreed and proposed", 0.8, "r", listOf(1, 3)),
                AbstractionItem("unsaid alone", 0.8, "r", listOf(2)),
            ),
        )

        val abstractions = abstractor(response, model).abstract(PropositionGroup.of("jonas", sources), 4)

        assertThat(abstractions.map { it.standing })
            .containsExactly(PropositionStanding.AGREED, null, null, null)
        val shown = model.captured["propositions"] as List<*>
        assertThat(model.captured["standings"]).isEqualTo(true)
        assertThat(shown.map { (it as Map<*, *>)["standing"] }).containsExactly("agreed (settled)", "agreed (settled)", null, "proposed (open)")
        assertThat((shown[2] as Map<*, *>).containsKey("standing")).isFalse()
    }

    @Test
    fun `the abstraction prompt shows a standing line only when one is said, and is unchanged without`() {
        val renderer = JinjavaTemplateRenderer(
            jinja = JinjaProperties(prefix = "classpath:/prompts/", suffix = ".jinja"),
            resourceLoader = DefaultResourceLoader(),
        )
        val plain = mapOf(
            "groupLabel" to "Jonas",
            "propositions" to listOf(
                mapOf("index" to 0, "text" to "Jonas paints", "confidence" to 0.8, "decay" to 0.1),
                mapOf("index" to 1, "text" to "Jonas sings", "confidence" to 0.7, "decay" to 0.2),
            ),
            "targetCount" to 1,
        )
        val unsaid = renderer.renderLoadedTemplate("dice/abstract_propositions", plain)
        assertThat(unsaid).doesNotContain("Standing")
        assertThat(unsaid).isEqualTo(renderer.renderLoadedTemplate("before/abstract_propositions", plain))

        val said = renderer.renderLoadedTemplate(
            "dice/abstract_propositions",
            plain + ("propositions" to listOf((plain["propositions"] as List<*>)[0] as Map<*, *> + ("standing" to "agreed (settled)"), (plain["propositions"] as List<*>)[1])) + ("standings" to true),
        )
        assertThat(said).contains("decay: 0.1)\n    Standing: agreed (settled)\n[1] \"Jonas sings\"")
        assertThat(said.lines().count { it.trim().startsWith("Standing:") }).isEqualTo(1)
        assertThat(said).contains("never present what is still open as settled")
        assertThat(unsaid).doesNotContain("still open")
    }

    private companion object {
        const val TEXT = "Jonas Weber schlägt Malerbetrieb Nord vor."
    }
}
