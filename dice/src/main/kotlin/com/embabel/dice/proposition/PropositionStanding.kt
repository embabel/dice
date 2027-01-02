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

import com.fasterxml.jackson.annotation.JsonCreator
import org.jetbrains.annotations.ApiStatus
import java.util.Locale

/**
 * Where what a proposition says stands: asked, proposed, agreed and so on.
 *
 * "If nobody objects by Friday, I'll go with Malerbetrieb Nord" proposes; it does not decide. A
 * proposition that drops the difference tells a proposal as settled. The model picks one of these
 * words, and the word is kept as the suggested proposition's `reasoning`.
 */
@ApiStatus.Experimental
enum class PropositionStanding {
    /** Someone asks for something, or asks a question. */
    ASKED,

    /** Someone proposes or offers something, not yet agreed. */
    PROPOSED,

    /** Someone agrees to or accepts something. */
    AGREED,

    /** Someone declines or refuses something. */
    DECLINED,

    /** Someone says something is being looked into, not yet decided. */
    UNDER_REVIEW,

    /** Someone says something is done. */
    DONE,

    /** A fact stated as such. */
    FACT,
    ;

    /** The word kept as a suggested proposition's `reasoning`: the name in lower case ("under_review"). */
    val word: String get() = name.lowercase(Locale.ROOT)

    companion object {

        /**
         * The standing a word names, whatever its case and spacing ("Under review", "under-review", "ASKED").
         *
         * @param word the word
         * @return the standing, or null for any other word
         */
        @JvmStatic
        fun of(word: String?): PropositionStanding? {
            val key = word?.trim()?.trim('.', '"', '\'')?.replace(Regex("[\\s-]+"), "_")?.uppercase(Locale.ROOT)
                ?: return null
            return entries.firstOrNull { it.name == key }
        }

        /**
         * Reads a standing from JSON, as leniently as [of].
         *
         * @param word the word the model wrote
         * @return the standing
         * @throws IllegalArgumentException when the word names none
         */
        @JvmStatic
        @JsonCreator
        fun fromJson(word: String): PropositionStanding =
            requireNotNull(of(word)) { "Not a standing: $word" }
    }
}
