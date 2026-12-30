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

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/** The canonical text keeps the letters and digits of every script, and drops only case, punctuation and spacing. */
class CanonicalPropositionTextTest {

    @Test
    fun `English drops case, punctuation and extra spaces`() {
        assertThat(canonicalPropositionText("  Claudia Carter has been at Meridian Labs for about 3 years. "))
            .isEqualTo("claudia carter has been at meridian labs for about 3 years")
    }

    @Test
    fun `trade marks and apostrophe look-alikes are dropped, not spelled as letters`() {
        assertThat(canonicalPropositionText("Acme\u2122 Care\u2120 don\u00B4t don\u02BCt don\u2019t"))
            .isEqualTo("acme care dont dont dont")
    }

    @Test
    fun `symbols are dropped even where NFKC would spell them as letters`() {
        assertThat(canonicalPropositionText("Acme\u2122 weighs 5 \u338F, \u2116 5 at \u3231\u5C71\u7530 \u24B6"))
            .isEqualTo("acme weighs 5 5 at \u5C71\u7530")
    }

    @Test
    fun `digits, ligatures and superscripts fold to their plain forms`() {
        assertThat(canonicalPropositionText("\u2460 \uFB01le 5 m\u00B2 \u216B")).isEqualTo("1 file 5 m2 xii")
    }

    @Test
    fun `a vulgar fraction is the same words as its digits around a slash`() {
        assertThat(canonicalPropositionText("\u00BD cup")).isEqualTo(canonicalPropositionText("1/2 cup")).isEqualTo("12 cup")
    }

    @Test
    fun `every Unicode space separates words, the next-line character included`() {
        assertThat(canonicalPropositionText("Anna\u0085zahlt\u00A0die\u2028Miete")).isEqualTo("anna zahlt die miete")
    }

    @Test
    fun `a variation selector chooses a glyph, not a word`() {
        assertThat(canonicalPropositionText("Great \uD83D\uDC4D\uFE0F")).isEqualTo("great")
        assertThat(canonicalPropositionText("\u845B\uDB40\uDD00\u98FE\u533A")).isEqualTo("\u845B\u98FE\u533A")
    }

    @Test
    fun `ASCII text comes out as it did with the ASCII-only rule`() {
        val ascii = (0 until 128).map { it.toChar() }.joinToString("") + " Don't, e.g. foo_bar\u000Bbaz -- 3.5% (x)"
        val asciiOnlyRule = ascii.lowercase(java.util.Locale.ROOT)
            .replace(Regex("[^a-z0-9\\s]"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        assertThat(canonicalPropositionText(ascii)).isEqualTo(asciiOnlyRule)
    }

    @Test
    fun `German keeps its umlauts and sharp s`() {
        assertThat(canonicalPropositionText("Müller zahlt die Straßenreinigung.")).isEqualTo("müller zahlt die straßenreinigung")
    }

    @ParameterizedTest
    @ValueSource(strings = ["田中さんは東京に住んでいる", "สมชายอาศัยอยู่ที่กรุงเทพ", "Ο Νίκος μένει στην Αθήνα", "Иван живёт в Москве", "राम दिल्ली में रहता है"])
    fun `a text in another script keeps its letters and marks`(text: String) {
        assertThat(canonicalPropositionText(text)).isEqualTo(text.lowercase(java.util.Locale.ROOT))
    }

    @Test
    fun `composed and decomposed forms are the same words`() {
        assertThat(canonicalPropositionText("Mu\u0308ller zahlt")).isEqualTo(canonicalPropositionText("M\u00fcller zahlt"))
    }

    @Test
    fun `full-width forms and ideographic spaces are the same words as their plain forms`() {
        assertThat(canonicalPropositionText("ＡＢＣ　社は　２０２６年に設立された。")).isEqualTo("abc 社は 2026年に設立された")
    }

    @Test
    fun `Japanese punctuation is dropped like English punctuation`() {
        assertThat(canonicalPropositionText("田中さんは、東京に住んでいる。")).isEqualTo("田中さんは東京に住んでいる")
    }
}
