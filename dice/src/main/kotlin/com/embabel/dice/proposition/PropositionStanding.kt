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
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.ValueDeserializer
import java.util.Locale

/**
 * Where what a proposition says stands: asked, proposed, agreed and so on.
 *
 * "If nobody objects by Friday, I'll go with Malerbetrieb Nord" proposes; it does not decide. A
 * proposition that drops the difference tells a proposal as settled. The model picks one of these
 * words, kept as the proposition's [Proposition.standing].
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

    /** The standing as a word, for text and logs: the name in lower case ("under_review"). */
    val word: String get() = name.lowercase(Locale.ROOT)

    companion object {

        /**
         * The [keyOf] a proposition with no standing: not a standing's name, which are identifiers,
         * so it cannot be mistaken for one, and not the empty string, which some SQL stores read as null.
         */
        const val UNSAID_KEY: String = "-"

        /**
         * The standing as a key that says which propositions are the same claim. Two propositions in
         * one context with the same text are the same claim only when their keys are equal: the
         * same words proposed and agreed are two claims, and so are the same words with a standing
         * and without one. Two without a standing are the same claim.
         *
         * The graph store's exact-text dedup keys on `(contextId, text, keyOf(standing))`, and the
         * duplicate sweep ([com.embabel.dice.projection.memory.DuplicateCollectorStrategy],
         * [com.embabel.dice.projection.memory.collector.MultiSignalCollectorStrategy]) never folds
         * two propositions whose keys differ, nor does session consolidation
         * ([com.embabel.dice.projection.memory.DefaultMemoryConsolidator]) reinforce or merge them.
         *
         * @param standing the standing, or null when none was said
         * @return the standing's name, or [UNSAID_KEY] for none
         */
        @JvmStatic
        fun keyOf(standing: PropositionStanding?): String = standing?.name ?: UNSAID_KEY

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

/**
 * Reads a stored [Proposition.standing] as leniently as [PropositionStanding.of]. A word this version
 * does not know (written by a later one) reads as null, unsaid, so one proposition cannot stop a
 * store from opening; the graph store reads its node property the same way. A model's answer is
 * still read strictly, by [PropositionStanding.fromJson].
 */
internal class StoredStandingDeserializer : ValueDeserializer<PropositionStanding?>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): PropositionStanding? =
        PropositionStanding.of(p.valueAsString)
}
