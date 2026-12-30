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
package com.embabel.dice.proposition

import com.embabel.agent.core.ContextId
import com.embabel.dice.common.support.diceFileJsonMapper
import com.embabel.dice.common.support.diceJsonMapper
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant

class PropositionStandingTest {

    private val ctx = ContextId("ctx-1")

    private val proposed = Proposition(
        contextId = ctx,
        text = "Jonas Weber schlägt Malerbetrieb Nord vor.",
        mentions = emptyList(),
        confidence = 0.9,
        contentRevised = Instant.parse("2026-01-01T00:00:00Z"),
        standing = PropositionStanding.PROPOSED,
    )

    @Test
    fun `a proposition has no standing unless one is given`() {
        assertThat(Proposition(contextId = ctx, text = "Lea wohnt in Hamburg.", mentions = emptyList(), confidence = 0.9).standing).isNull()
        assertThat(SuggestedProposition(text = "x", confidence = 0.5).toProposition(listOf("c"), ctx).standing).isNull()
    }

    @Test
    fun `a change of standing is new content`() {
        val agreed = proposed.withStanding(PropositionStanding.AGREED)
        assertThat(agreed.standing).isEqualTo(PropositionStanding.AGREED)
        assertThat(agreed.contentRevised).isAfter(proposed.contentRevised)
        assertThat(agreed.lastContentRevision).isNotNull()
        val same = proposed.withStanding(PropositionStanding.PROPOSED)
        assertThat(same.lastContentRevision).isNull()
    }

    @Test
    fun `drafts and the DSL carry the standing`() {
        assertThat(proposed.toDraft().toProposition()).isEqualTo(proposed)
        assertThat(proposed.toDraft().withStanding(PropositionStanding.DECLINED).toProposition().standing).isEqualTo(PropositionStanding.DECLINED)
        val built = Proposition(ctx, "Claire demande le devis.", 0.9) { standing(PropositionStanding.ASKED) }
        assertThat(built.standing).isEqualTo(PropositionStanding.ASKED)
    }

    @Test
    fun `JSON keeps the standing by name, and JSON written before it existed reads as none`() {
        val json = diceJsonMapper().writeValueAsString(proposed)
        assertThat(json).contains("\"standing\":\"PROPOSED\"")
        assertThat(diceFileJsonMapper().readValue(json, Proposition::class.java).standing).isEqualTo(PropositionStanding.PROPOSED)
        val older = diceJsonMapper().writeValueAsString(proposed.copy(standing = null))
        assertThat(older).doesNotContain("\"standing\"")
        assertThat(diceFileJsonMapper().readValue(older, Proposition::class.java).standing).isNull()
        val draft = diceJsonMapper().readValue(diceJsonMapper().writeValueAsString(proposed.toDraft()), PropositionDraft::class.java)
        assertThat(draft.standing).isEqualTo(PropositionStanding.PROPOSED)
    }

    @Test
    fun `a stored standing this version does not know reads as unsaid, not as an error`() {
        val json = diceJsonMapper().writeValueAsString(proposed).replace("\"PROPOSED\"", "\"SUPERSEDED_BY_VOTE\"")
        assertThat(diceFileJsonMapper().readValue(json, Proposition::class.java).standing).isNull()
        assertThat(diceJsonMapper().readValue(json, Proposition::class.java).standing).isNull()
        val lenient = json.replace("\"SUPERSEDED_BY_VOTE\"", "\"under review\"")
        assertThat(diceFileJsonMapper().readValue(lenient, Proposition::class.java).standing).isEqualTo(PropositionStanding.UNDER_REVIEW)
    }

    @Test
    fun `the Java factory takes a standing`() {
        val now = Instant.now()
        val p = Proposition.create(
            id = "p1", contextIdValue = "ctx-1", text = "t", mentions = emptyList(), confidence = 0.9, decay = 0.0,
            reasoning = null, grounding = emptyList(), created = now, revised = now, status = PropositionStatus.ACTIVE,
            standing = PropositionStanding.DONE,
        )
        assertThat(p.standing).isEqualTo(PropositionStanding.DONE)
    }
}
