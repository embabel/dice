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

import com.embabel.agent.core.ContextId
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.PropositionStanding
import com.embabel.dice.storage.model.UNSAID_STANDING_KEY
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** How the graph mapper stores a proposition's standing: by name, absent when unsaid. */
class PropositionGraphMapperStandingTest {

    private fun proposition(standing: PropositionStanding?) = Proposition(
        contextId = ContextId("ctx-1"),
        text = "Claire Dubois demande le devis.",
        mentions = emptyList(),
        confidence = 0.9,
        standing = standing,
    )

    @Test
    fun `a standing is stored by name and read back`() {
        val view = PropositionGraphMapper.toView(proposition(PropositionStanding.UNDER_REVIEW))
        assertEquals("UNDER_REVIEW", view.proposition.standing)
        assertEquals(PropositionStanding.UNDER_REVIEW, PropositionGraphMapper.toProposition(view).standing)
    }

    @Test
    fun `no standing is no property, and a name this version does not know reads as unsaid`() {
        val view = PropositionGraphMapper.toView(proposition(null))
        assertNull(view.proposition.standing)
        assertNull(PropositionGraphMapper.toProposition(view).standing)
        val later = view.copy(proposition = view.proposition.copy(standing = "SUPERSEDED_BY_VOTE"))
        assertNull(PropositionGraphMapper.toProposition(later).standing)
    }

    @Test
    fun `the dedup key is the standing's key, the one the duplicate sweep compares`() {
        for (standing in PropositionStanding.entries + listOf(null)) {
            assertEquals(
                PropositionStanding.keyOf(standing),
                PropositionGraphMapper.toView(proposition(standing)).proposition.standingKey,
            )
        }
        assertEquals(PropositionStanding.UNSAID_KEY, UNSAID_STANDING_KEY)
    }
}
