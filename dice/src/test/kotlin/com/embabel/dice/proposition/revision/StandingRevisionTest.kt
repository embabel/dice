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
import com.embabel.common.ai.model.LlmOptions
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.PropositionStanding
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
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
    fun `a reinforcement keeps a stored standing and takes the evidence's when none was said`() {
        val text = "Jonas Weber schlägt Malerbetrieb Nord vor."
        val proposed = proposition(text, PropositionStanding.PROPOSED, "c1")
        assertThat(reinforce(proposed, proposition(text, PropositionStanding.AGREED, "c2"), rule).standing)
            .isEqualTo(PropositionStanding.PROPOSED)
        assertThat(reinforce(proposed, proposition(text, null, "c2"), rule).standing)
            .isEqualTo(PropositionStanding.PROPOSED)

        val filled = reinforce(proposition(text, null, "c1"), proposition(text, PropositionStanding.PROPOSED, "c2"), rule)
        assertThat(filled.standing).isEqualTo(PropositionStanding.PROPOSED)
        assertThat(filled.lastContentRevision).isEqualTo(filled.contentRevised)
    }

    @Test
    fun `the classifier is told a new proposition's standing when it has no reasoning`() {
        val model = slot<Map<String, Any>>()
        val creating = mockk<PromptRunner.Creating<ClassificationResponse>>()
        every { creating.fromTemplate(any(), capture(model)) } returns ClassificationResponse()
        val runner = mockk<PromptRunner>()
        every { runner.withId(any()) } returns runner
        every { runner.creating(ClassificationResponse::class.java) } returns creating
        val ai = mockk<Ai>()
        every { ai.withLlm(any<LlmOptions>()) } returns runner
        val reviser = LlmPropositionReviser(llmOptions = LlmOptions(), ai = ai)
        val candidate = proposition("Jonas Weber wählt Malerbetrieb Nord.", null, "c1")

        reviser.classify(proposition("Jonas Weber schlägt Malerbetrieb Nord vor.", PropositionStanding.PROPOSED, "c2"), listOf(candidate))
        assertThat((model.captured["newProposition"] as Map<*, *>)["reasoning"]).isEqualTo("proposed")

        reviser.classify(proposition("Lea wohnt in Hamburg.", null, "c3"), listOf(candidate))
        assertThat((model.captured["newProposition"] as Map<*, *>)["reasoning"]).isEqualTo("N/A")
    }
}
