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
    fun `a grounding found only inside a longer word is dropped`() {
        val english = ExtractionUnit("I'll return the keys on Friday")
        assertThat(GroundingInSource().check(proposition("t", "turn"), english))
            .isEqualTo(PropositionVerdict.Dropped(GroundingInSource.GROUNDING_NOT_IN_SOURCE))
        assertThat(GroundingInSource().check(proposition("t", "keys on Fri"), english)).isInstanceOf(PropositionVerdict.Dropped::class.java)
        assertThat(GroundingInSource().check(proposition("t", "380"), unit)).isInstanceOf(PropositionVerdict.Dropped::class.java)
    }

    @Test
    fun `a German grounding matching mid-word is dropped`() {
        val german = ExtractionUnit("Wir besprechen morgen das Gegenangebot.")
        assertThat(GroundingInSource().check(proposition("t", "sprechen"), german)).isInstanceOf(PropositionVerdict.Dropped::class.java)
        assertThat(GroundingInSource().check(proposition("t", "angebot"), german)).isInstanceOf(PropositionVerdict.Dropped::class.java)
        assertThat(GroundingInSource().check(proposition("t", "Gegenangebot"), german)).isInstanceOf(PropositionVerdict.Kept::class.java)
    }

    @Test
    fun `a whole-word grounding is kept, at the ends of the text too`() {
        val english = ExtractionUnit("I'll return the keys on Friday")
        assertThat(GroundingInSource().check(proposition("t", "return the keys"), english)).isInstanceOf(PropositionVerdict.Kept::class.java)
        assertThat(GroundingInSource().check(proposition("t", "I'll return"), english)).isInstanceOf(PropositionVerdict.Kept::class.java)
        assertThat(GroundingInSource().check(proposition("t", "on Friday."), english)).isInstanceOf(PropositionVerdict.Kept::class.java)
        assertThat(GroundingInSource().check(proposition("t", "Malerbetrieb Nord"), unit)).isInstanceOf(PropositionVerdict.Kept::class.java)
    }

    @Test
    fun `scripts written without spaces are still found inside the text`() {
        val chinese = ExtractionUnit("我们明天下午三点在会议室开会。")
        assertThat(GroundingInSource().check(proposition("t", "会议室开会"), chinese)).isInstanceOf(PropositionVerdict.Kept::class.java)
        val japanese = ExtractionUnit("田中さんは金曜日に鍵を返します。")
        assertThat(GroundingInSource().check(proposition("t", "金曜日に鍵を返"), japanese)).isInstanceOf(PropositionVerdict.Kept::class.java)
        val thai = ExtractionUnit("ฉันจะคืนกุญแจวันศุกร์")
        assertThat(GroundingInSource().check(proposition("t", "คืนกุญแจ"), thai)).isInstanceOf(PropositionVerdict.Kept::class.java)
        assertThat(GroundingInSource().check(proposition("t", "会议"), thai)).isInstanceOf(PropositionVerdict.Dropped::class.java)
    }

    @Test
    fun `a Latin word beside a script without spaces is a whole word`() {
        val mixed = ExtractionUnit("我们用Kotlin写代码")
        assertThat(GroundingInSource().check(proposition("t", "Kotlin"), mixed)).isInstanceOf(PropositionVerdict.Kept::class.java)
        assertThat(GroundingInSource().check(proposition("t", "Kotl"), mixed)).isInstanceOf(PropositionVerdict.Dropped::class.java)
    }

    @Test
    fun `a combining mark that does not compose keeps the word whole`() {
        val russian = ExtractionUnit("Это заме\u0301тка о встрече.")
        assertThat(GroundingInSource().check(proposition("t", "тка"), russian)).isInstanceOf(PropositionVerdict.Dropped::class.java)
        assertThat(GroundingInSource().check(proposition("t", "заметка"), russian)).isInstanceOf(PropositionVerdict.Kept::class.java)
    }

    @Test
    fun `a later whole occurrence is found after one inside a word`() {
        val english = ExtractionUnit("We return on Monday, then turn left.")
        assertThat(GroundingInSource().check(proposition("t", "turn"), english)).isInstanceOf(PropositionVerdict.Kept::class.java)
    }

    @Test
    fun `digits beside letters are one word, punctuation and emoji are edges`() {
        val english = ExtractionUnit("The box has 4000MB free \uD83D\uDE00 and I\u2019ll e-mail you.")
        assertThat(GroundingInSource().check(proposition("t", "4000"), english)).isInstanceOf(PropositionVerdict.Dropped::class.java)
        assertThat(GroundingInSource().check(proposition("t", "4000MB"), english)).isInstanceOf(PropositionVerdict.Kept::class.java)
        assertThat(GroundingInSource().check(proposition("t", "free and"), english)).isInstanceOf(PropositionVerdict.Kept::class.java)
        assertThat(GroundingInSource().check(proposition("t", "I'll"), english)).isInstanceOf(PropositionVerdict.Kept::class.java)
        assertThat(GroundingInSource().check(proposition("t", "mail you"), english)).isInstanceOf(PropositionVerdict.Kept::class.java)
        assertThat(GroundingInSource().check(proposition("t", "ail you"), english)).isInstanceOf(PropositionVerdict.Dropped::class.java)
    }

    @Test
    fun `scripts outside the spaced set are found inside a word, as mention grounding finds them`() {
        val korean = ExtractionUnit("민수는 서울에서 일한다.")
        assertThat(GroundingInSource().check(proposition("t", "서울"), korean)).isInstanceOf(PropositionVerdict.Kept::class.java)
        val arabic = ExtractionUnit("ذهبت إلى المدرسة")
        assertThat(GroundingInSource().check(proposition("t", "مدرسة"), arabic)).isInstanceOf(PropositionVerdict.Kept::class.java)
    }

    @Test
    fun `word edges are found after letters outside the basic plane`() {
        val mixed = ExtractionUnit("\uD840\uDC0B\uD840\uDC0B I return")
        assertThat(GroundingInSource().check(proposition("t", "turn"), mixed)).isInstanceOf(PropositionVerdict.Dropped::class.java)
        assertThat(GroundingInSource().check(proposition("t", "return"), mixed)).isInstanceOf(PropositionVerdict.Kept::class.java)
    }

    @Test
    fun `a symbol spelled out as letters leaves a word edge`() {
        val english = ExtractionUnit("Acme\u2122 ships today.")
        assertThat(GroundingInSource().check(proposition("t", "Acme"), english)).isInstanceOf(PropositionVerdict.Kept::class.java)
    }

    @Test
    fun `numbers are compared as digits, whatever their separators`() {
        assertThat(NumbersInSource.numbersIn("1,240 at 09:30 on 15. Mai")).containsExactlyInAnyOrder("1240", "9.3", "15")
        assertThat(NumbersInSource.numbersIn("3,50 € um 10:00 Uhr")).containsExactlyInAnyOrder("3.5", "10")
        assertThat(NumbersInSource.numbersIn("am 15.05.2026, Version 2.1.3")).doesNotContain("15.05", "15.5", "2.1", "1.3")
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

    @Test
    fun `a time or decimal written another way is the same number (English)`() {
        val english = ExtractionUnit("Let's meet at 10 o'clock; the coffee is 3.5 dollars and the bus leaves at 8:30.")
        for (same in listOf("They meet at 10:00.", "The coffee costs 3.50 dollars.", "The bus leaves at 08:30.")) {
            assertThat(NumbersInSource.check(proposition(same), english)).describedAs(same).isInstanceOf(PropositionVerdict.Kept::class.java)
        }
        for (other in listOf("They meet at 10:30.", "The coffee costs 350 dollars.", "The bus leaves at 8:35.")) {
            assertThat(NumbersInSource.check(proposition(other), english)).describedAs(other).isInstanceOf(PropositionVerdict.Dropped::class.java)
        }
    }

    @Test
    fun `a time or decimal written another way is the same number (German)`() {
        val german = ExtractionUnit("Wir treffen uns um 10 Uhr, der Kaffee kostet 3,5 Euro, und der Bus fährt um 8.30 Uhr.")
        for (same in listOf("Das Treffen ist um 10:00 Uhr.", "Der Kaffee kostet 3,50 Euro.", "Der Bus fährt um 08:30.")) {
            assertThat(NumbersInSource.check(proposition(same), german)).describedAs(same).isInstanceOf(PropositionVerdict.Kept::class.java)
        }
        val date = ExtractionUnit("Die Rechnung ist am 15.05.2026 fällig.")
        assertThat(NumbersInSource.check(proposition("Die Rechnung ist am 15.5.2026 fällig."), date)).isInstanceOf(PropositionVerdict.Kept::class.java)
        for (other in listOf("Das Treffen ist um 10:30 Uhr.", "Der Kaffee kostet 350 Euro.", "Der Kaffee kostet 3,05 Euro.")) {
            assertThat(NumbersInSource.check(proposition(other), german)).describedAs(other).isInstanceOf(PropositionVerdict.Dropped::class.java)
        }
    }

    @Test
    fun `a time or decimal written another way is the same number (French)`() {
        val french = ExtractionUnit("Rendez-vous à 10h, le café coûte 3,5 € et le train part à 8h30.")
        for (same in listOf("Le rendez-vous est à 10:00.", "Le café coûte 3,50 €.", "Le train part à 08:30.")) {
            assertThat(NumbersInSource.check(proposition(same), french)).describedAs(same).isInstanceOf(PropositionVerdict.Kept::class.java)
        }
        for (other in listOf("Le rendez-vous est à 10h30.", "Le café coûte 350 €.", "Le train part à 9h30.")) {
            assertThat(NumbersInSource.check(proposition(other), french)).describedAs(other).isInstanceOf(PropositionVerdict.Dropped::class.java)
        }
    }
}
