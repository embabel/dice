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
package com.embabel.dice.proposition.extraction.assembly

import com.embabel.dice.proposition.SuggestedProposition
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class PropositionChecksTest {

    private fun proposition(text: String, vararg grounding: String) =
        SuggestedProposition(text = text, confidence = 0.9, grounding = grounding.toList())

    private val unit = ExtractionUnit(
        text = "Wenn niemand bis Freitag, 15. Mai, widerspricht, nehme ich das Angebot von Malerbetrieb Nord über 3.800 Euro an.",
        speaker = "Jonas Weber",
        earlier = listOf(Turn("Das zweite Angebot liegt bei 4.150 Euro.", "Lea Brandt")),
    )

    @Test
    fun `a grounding copied with other case, spacing and punctuation is the source's words`() {
        val p = proposition("Jonas Weber schlägt vor, das Angebot anzunehmen.", "nehme ich das Angebot von Malerbetrieb Nord  über 3800 Euro an")
        assertThat(GroundingInSource().check(p, unit)).isEqualTo(PropositionVerdict.Kept(p))
    }

    @Test
    fun `a grounding in other words is dropped`() {
        val p = proposition("Jonas Weber wählt Malerbetrieb Nord.", "Jonas wählt Malerbetrieb Nord")
        assertThat(GroundingInSource().check(p, unit)).isEqualTo(PropositionVerdict.Dropped(GroundingInSource.GROUNDING_NOT_IN_SOURCE))
    }

    @Test
    fun `a grounding found only in an earlier turn is not this turn's`() {
        val p = proposition("Lea Brandt nennt ein zweites Angebot.", "Das zweite Angebot liegt bei 4.150 Euro")
        assertThat(GroundingInSource().check(p, unit)).isInstanceOf(PropositionVerdict.Dropped::class.java)
    }

    @Test
    fun `no grounding is dropped, and only the strings found are kept`() {
        assertThat(GroundingInSource().check(proposition("x"), unit)).isEqualTo(PropositionVerdict.Dropped(GroundingInSource.NO_GROUNDING))
        val p = proposition("Jonas Weber schlägt vor, das Angebot anzunehmen.", "message 1 (OTHER)", "bis Freitag, 15. Mai")
        assertThat(GroundingInSource().check(p, unit)).isEqualTo(PropositionVerdict.Kept(p.copy(grounding = listOf("bis Freitag, 15. Mai"))))
    }

    @Test
    fun `accents count and a single letter does not ground`() {
        val french = ExtractionUnit("Claire a trouvé une solution élégante.")
        assertThat(GroundingInSource().check(proposition("t", "une solution elegante"), french)).isInstanceOf(PropositionVerdict.Dropped::class.java)
        assertThat(GroundingInSource().check(proposition("t", "UNE SOLUTION ÉLÉGANTE"), french)).isInstanceOf(PropositionVerdict.Kept::class.java)
        assertThat(GroundingInSource().check(proposition("t", "a"), french)).isInstanceOf(PropositionVerdict.Dropped::class.java)
    }

    @Test
    fun `numbers are compared as digits, whatever their separators`() {
        assertThat(NumbersInSource.numbersIn("1,240 at 09:30 on 15. Mai")).containsExactlyInAnyOrder("1240", "9", "30", "15")
        assertThat(NumbersInSource.numbersIn("3.800 Euro")).containsExactly("3800")
        assertThat(NumbersInSource.sourceNumbers("Le devis s'élève à 1 240 €.")).contains("1240", "1", "240")
    }

    @Test
    fun `a number nobody wrote drops the proposition, one from an earlier turn does not`() {
        val kept = proposition("Jonas Weber nimmt das Angebot über 3800 Euro an, wenn bis 15. Mai niemand widerspricht.")
        assertThat(NumbersInSource.check(kept, unit)).isEqualTo(PropositionVerdict.Kept(kept))
        val earlier = proposition("Das andere Angebot kostet 4150 Euro.")
        assertThat(NumbersInSource.check(earlier, unit)).isEqualTo(PropositionVerdict.Kept(earlier))
        val invented = proposition("Jonas Weber entscheidet am 15. Mai 2027.")
        assertThat(NumbersInSource.check(invented, unit)).isEqualTo(PropositionVerdict.Dropped(NumbersInSource.NUMBER_NOT_IN_SOURCE))
    }

    @Test
    fun `French space-grouped thousands count`() {
        val french = ExtractionUnit("Le devis de Martin s'élève à 1 240 € pour la chaudière.")
        assertThat(NumbersInSource.check(proposition("Martin propose 1240 €."), french)).isInstanceOf(PropositionVerdict.Kept::class.java)
        assertThat(NumbersInSource.check(proposition("Martin propose 1 240 €."), french)).isInstanceOf(PropositionVerdict.Kept::class.java)
        assertThat(NumbersInSource.check(proposition("Martin propose 1 250 €."), french)).isInstanceOf(PropositionVerdict.Dropped::class.java)
    }

    @Test
    fun `a list of numbers in the source counts each number`() {
        val rooms = ExtractionUnit("Wir haben die Zimmer 101,102 und 103 gebucht.")
        assertThat(NumbersInSource.check(proposition("Zimmer 101 ist gebucht."), rooms)).isInstanceOf(PropositionVerdict.Kept::class.java)
        assertThat(NumbersInSource.check(proposition("Zimmer 104 ist gebucht."), rooms)).isInstanceOf(PropositionVerdict.Dropped::class.java)
    }

    @Test
    fun `full-width digits count as the digits they are`() {
        val japanese = ExtractionUnit("会議は１２月３日です。")
        assertThat(NumbersInSource.check(proposition("会議は12月3日です。"), japanese)).isInstanceOf(PropositionVerdict.Kept::class.java)
        assertThat(NumbersInSource.check(proposition("会議は12月4日です。"), japanese)).isInstanceOf(PropositionVerdict.Dropped::class.java)
    }
}
