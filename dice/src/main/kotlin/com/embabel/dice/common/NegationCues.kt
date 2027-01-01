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
package com.embabel.dice.common

import java.util.Locale

/**
 * A lexical scan for negation and cessation cues ("not", "no longer", "left"), shared by the checks
 * that refuse to fold two propositions of opposite polarity.
 *
 * It is a cue-word scan, not a semantic model: it can misfire on a cue used non-negatively
 * ("left a message") and miss negation phrased without a cue word.
 */
internal object NegationCues {

    /**
     * Whether [text] carries a negation or cessation cue, a word or a short phrase. Case is ignored,
     * and a typographic apostrophe counts as a plain one.
     *
     * @param text the text to scan
     * @return true when a cue is present
     */
    fun containsNegation(text: String): Boolean {
        // A typographic apostrophe ("didn’t") reads as a plain one, or the word splits in two.
        val lower = text.lowercase(Locale.ROOT).replace('\u2019', '\'')
        if (NEGATION_PHRASES.any { lower.contains(it) }) return true
        return lower.split(NON_WORD).any { it.isNotBlank() && it in NEGATION_WORDS }
    }

    private val NON_WORD = Regex("[^a-z']+")

    /** Multi-word cues that signal negation or a state that has ended. */
    private val NEGATION_PHRASES = listOf(
        "no longer",
        "used to",
        "no more",
    )

    /**
     * Single-word negation / cessation cues. Kept small and obvious; expanding it trades more
     * contradiction catches for more false vetoes.
     */
    private val NEGATION_WORDS = setOf(
        "not", "no", "never", "none",
        "left", "quit", "resigned", "departed", "former", "formerly",
        "stopped", "ceased", "ended",
        "isn't", "wasn't", "aren't", "weren't", "doesn't", "didn't", "don't",
        "hasn't", "haven't", "hadn't", "couldn't", "wouldn't", "shouldn't",
        "won't", "can't", "cannot", "without",
    )
}
