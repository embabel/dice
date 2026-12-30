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
import com.embabel.dice.proposition.store.JsonFilePropositionRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/** Standings as an application's own words, each on one of four stages. */
class StandingVocabularyTest {

    private val medicine = StandingVocabulary.of(
        PropositionStanding("suspected", StandingStage.OPEN, "Someone suspects it; not confirmed."),
        PropositionStanding("confirmed", StandingStage.SETTLED),
        PropositionStanding("ruled out", StandingStage.REJECTED),
    )

    @Test
    fun `the default vocabulary is mail's seven words, by the names stored before`() {
        assertThat(StandingVocabulary.DEFAULT.standings.map { it.name })
            .containsExactly("ASKED", "PROPOSED", "AGREED", "DECLINED", "UNDER_REVIEW", "DONE", "FACT")
        assertThat(StandingVocabulary.DEFAULT.standings.map { it.stage }).containsExactly(
            StandingStage.OPEN, StandingStage.OPEN, StandingStage.SETTLED, StandingStage.REJECTED,
            StandingStage.OPEN, StandingStage.SETTLED, StandingStage.SETTLED,
        )
        assertThat(PropositionStanding.UNDER_REVIEW.word).isEqualTo("under_review")
        assertThat(PropositionStanding.of("Under review")).isEqualTo(PropositionStanding.UNDER_REVIEW)
        assertThat(PropositionStanding.keyOf(PropositionStanding.AGREED)).isEqualTo("AGREED")
        assertThat(PropositionStanding.keyOf(null)).isEqualTo(PropositionStanding.UNSAID_KEY)
    }

    @Test
    fun `an application's words read leniently, each with its stage, and other words read as none`() {
        val ruledOut = medicine.of("Ruled-Out")!!
        assertThat(ruledOut.name).isEqualTo("RULED_OUT")
        assertThat(ruledOut.word).isEqualTo("ruled_out")
        assertThat(ruledOut.stage).isEqualTo(StandingStage.REJECTED)
        assertThat(medicine.of("suspected")?.description).isEqualTo("Someone suspects it; not confirmed.")
        assertThat(medicine.of("agreed")).isNull()
        assertThat(medicine.of(null)).isNull()
        assertThat(StandingVocabulary.DEFAULT.of("ruled out")).isNull()
        assertThat(ruledOut in medicine).isTrue()
        assertThat(PropositionStanding.AGREED in medicine).isFalse()
    }

    @Test
    fun `the word is the identity, so the same words proposed and agreed stay two claims`() {
        assertThat(PropositionStanding("proposed", StandingStage.OPEN)).isEqualTo(PropositionStanding.PROPOSED)
        assertThat(PropositionStanding.keyOf(medicine.of("confirmed"))).isEqualTo("CONFIRMED")
        assertThat(PropositionStanding.keyOf(medicine.of("confirmed")))
            .isNotEqualTo(PropositionStanding.keyOf(medicine.of("suspected")))
    }

    @Test
    fun `a vocabulary can be built from words and stages`() {
        val news = StandingVocabulary.fromStages(linkedMapOf("alleged" to StandingStage.OPEN, "denied" to StandingStage.REJECTED))
        assertThat(news.standings.map { it.name }).containsExactly("ALLEGED", "DENIED")
        assertThat(news.of("denied")?.stage).isEqualTo(StandingStage.REJECTED)
    }

    @Test
    fun `a word must be a word, said once, and never the one kept for none`() {
        assertThatThrownBy { PropositionStanding(" ", StandingStage.OPEN) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { PropositionStanding("-", StandingStage.OPEN) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { PropositionStanding("2nd opinion", StandingStage.OPEN) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { PropositionStanding("unsaid", StandingStage.OPEN) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy {
            StandingVocabulary.of(PropositionStanding("draft", StandingStage.OPEN), PropositionStanding("Draft", StandingStage.SETTLED))
        }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { StandingVocabulary.of(emptyList()) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThat(PropositionStanding("überprüft", StandingStage.SETTLED).name).isEqualTo("ÜBERPRÜFT")
    }

    @Test
    fun `JSON written by the fixed standings still reads, and an application's words read with its vocabulary`() {
        // A proposition as the branch's enum wrote it: the standing by name.
        val stored = """{"id":"p1","contextId":"ctx-1","text":"Jonas proposes Malerbetrieb Nord","mentions":[],""" +
            """"confidence":0.9,"standing":"PROPOSED"}"""
        assertThat(diceFileJsonMapper().readValue(stored, Proposition::class.java).standing).isEqualTo(PropositionStanding.PROPOSED)

        val p = Proposition(contextId = ContextId("ctx-1"), text = "Lyme disease", mentions = emptyList(), confidence = 0.9,
            standing = medicine.of("ruled out"))
        val json = diceJsonMapper().writeValueAsString(p)
        assertThat(json).contains("\"standing\":\"RULED_OUT\"")
        // Read without the vocabulary, the word is unknown, so unsaid, as any word this version does not know.
        assertThat(diceFileJsonMapper().readValue(json, Proposition::class.java).standing).isNull()
        val read = diceFileJsonMapper().readerFor(Proposition::class.java)
            .withAttribute(StandingVocabulary.JSON_ATTRIBUTE, medicine)
            .readValue<Proposition>(json)
        assertThat(read.standing).isEqualTo(medicine.of("ruled out"))
        assertThat(read.standing?.stage).isEqualTo(StandingStage.REJECTED)
    }

    @Test
    fun `the JSON file store reads its file with its vocabulary`(@TempDir dir: Path) {
        val file = dir.resolve("props.json")
        val p = Proposition(contextId = ContextId("ctx-1"), text = "Lyme disease", mentions = emptyList(), confidence = 0.9,
            standing = medicine.of("suspected"))
        JsonFilePropositionRepository(file, null, medicine).save(p)
        assertThat(Files.readString(file)).contains("\"standing\":\"SUSPECTED\"")

        assertThat(JsonFilePropositionRepository(file, null, medicine).findById(p.id)?.standing?.stage).isEqualTo(StandingStage.OPEN)
        assertThat(JsonFilePropositionRepository(file).findById(p.id)?.standing).isNull()
    }
}
