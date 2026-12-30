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

import com.fasterxml.jackson.annotation.JsonValue
import org.jetbrains.annotations.ApiStatus
import tools.jackson.core.JsonParser
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.annotation.JsonDeserialize
import java.util.Locale

/**
 * The stage a standing word is at, whatever the application calls it. Every word of a
 * [StandingVocabulary] maps onto one, so code that reasons about standings (a resolver, a prompt that
 * says which standings cannot both hold) works for any vocabulary, while the word itself stays the
 * claim's identity.
 */
@ApiStatus.Experimental
enum class StandingStage {
    /** Not decided yet; it can still go either way: asked, proposed, suspected, alleged, a draft, under review. */
    OPEN,

    /** Holds: agreed, confirmed, enacted, done, a fact. */
    SETTLED,

    /** Said no to: declined, ruled out, refuted, denied. */
    REJECTED,

    /** Held once, then taken back: retracted, repealed, superseded. */
    WITHDRAWN,
    ;

    /** The stage as a word, for text and prompts: the name in lower case ("open"). */
    val word: String get() = name.lowercase(Locale.ROOT)
}

/**
 * Where what a proposition says stands: asked, proposed, agreed and so on.
 *
 * "If nobody objects by Friday, I'll go with Malerbetrieb Nord" proposes; it does not decide. A
 * proposition that drops the difference tells a proposal as settled. The model picks one of the words
 * of a [StandingVocabulary], kept as the proposition's [Proposition.standing].
 *
 * A standing is a word ([name]) on a [stage]. The word is its identity: two standings are equal when
 * their names are, and the same words proposed and agreed are two claims ([keyOf]). The stage says
 * what the word means to code that reasons about standings. Mail's seven words ([ASKED] to [FACT])
 * are [StandingVocabulary.DEFAULT]; an application with other words (medicine's suspected and ruled
 * out, law's draft, enacted and repealed) declares its own vocabulary.
 *
 * Stored, and in JSON, a standing is its name alone, so a vocabulary must name the stage of every word
 * it reads back; a stored word not in the vocabulary reads as no standing.
 *
 * @param word the word, in any case, with spaces or hyphens between its parts ("ruled out"); kept as
 *   [name]. It must start with a letter and hold only letters, digits and those separators, and it
 *   cannot be `unsaid`, the word Prolog rules use for no standing.
 * @property stage what the word means to code that reasons about standings
 * @property description what the word means, for a prompt that asks a model for it; null to say only its stage
 */
@ApiStatus.Experimental
@JsonDeserialize(using = StoredStandingDeserializer::class)
class PropositionStanding @JvmOverloads constructor(
    word: String,
    val stage: StandingStage,
    val description: String? = null,
) {

    /** The word as a key: upper case, parts joined by underscores ("RULED_OUT"). Stored and written to JSON. */
    @get:JsonValue
    val name: String = requireNotNull(normalize(word)?.takeIf { WORD.matches(it) && it != UNSAID_WORD }) {
        "Not a standing word: '$word' (a letter, then letters, digits, spaces, hyphens or underscores; not 'unsaid')"
    }

    /** The standing as a word, for text and logs: the name in lower case ("under_review"). */
    val word: String get() = name.lowercase(Locale.ROOT)

    /** Equal when the names are: the word is the identity. */
    override fun equals(other: Any?): Boolean = other is PropositionStanding && other.name == name

    override fun hashCode(): Int = name.hashCode()

    /** The name, as an enum constant printed. */
    override fun toString(): String = name

    companion object {

        // Before the words below, which are checked against it as they are made.
        private val WORD = Regex("\\p{L}[\\p{L}\\p{N}_]*")

        /** Someone asks for something, or asks a question. */
        @JvmField
        val ASKED: PropositionStanding = PropositionStanding("ASKED", StandingStage.OPEN, "someone asks for something, or asks a question")

        /** Someone proposes or offers something, not yet agreed. */
        @JvmField
        val PROPOSED: PropositionStanding = PropositionStanding("PROPOSED", StandingStage.OPEN, "someone proposes or offers something, not yet agreed")

        /** Someone agrees to or accepts something. */
        @JvmField
        val AGREED: PropositionStanding = PropositionStanding("AGREED", StandingStage.SETTLED, "someone agrees to or accepts something")

        /** Someone declines or refuses something. */
        @JvmField
        val DECLINED: PropositionStanding = PropositionStanding("DECLINED", StandingStage.REJECTED, "someone declines or refuses something")

        /** Someone says something is being looked into, not yet decided. */
        @JvmField
        val UNDER_REVIEW: PropositionStanding =
            PropositionStanding("UNDER_REVIEW", StandingStage.OPEN, "someone says it is being looked into, not yet decided")

        /** Someone says something is done. */
        @JvmField
        val DONE: PropositionStanding = PropositionStanding("DONE", StandingStage.SETTLED, "someone says it is done")

        /** A fact stated as such. */
        @JvmField
        val FACT: PropositionStanding = PropositionStanding("FACT", StandingStage.SETTLED, "a fact stated as such")

        /**
         * The [keyOf] a proposition with no standing: not a standing's name, which start with a letter,
         * so it cannot be mistaken for one, and not the empty string, which some SQL stores read as null.
         */
        const val UNSAID_KEY: String = "-"

        /**
         * The standing as a key that says which propositions are the same claim. Two propositions in
         * one context with the same text are the same claim only when their keys are equal: the
         * same words proposed and agreed are two claims, and so are the same words with a standing
         * and without one. Two without a standing are the same claim. The key is the word, never
         * the stage: "suspected" and "alleged" are both open and still two claims.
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
         * The standing of mail's words ([StandingVocabulary.DEFAULT]) a word names, whatever its case
         * and spacing ("Under review", "under-review", "ASKED").
         *
         * @param word the word
         * @return the standing, or null for any other word
         */
        @JvmStatic
        fun of(word: String?): PropositionStanding? = StandingVocabulary.DEFAULT.of(word)

        /** The word Prolog rules and logs use for no standing, so never a standing's own. */
        internal const val UNSAID_WORD: String = "UNSAID"

        /** A word as a name: trimmed of spaces, stops and quotes, parts joined by underscores, upper case; null when blank. */
        internal fun normalize(word: String?): String? =
            word?.trim()?.trim('.', '"', '\'')?.replace(Regex("[\\s-]+"), "_")?.uppercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
    }
}

/**
 * The words an application's propositions may stand in, each on a [StandingStage].
 *
 * Mail and meetings ask, propose, agree, decline, review, finish and state facts: [DEFAULT]. Medicine
 * suspects and rules out, science retracts and replicates, law drafts, enacts and repeals, news
 * alleges and denies. An application declares its words once and gives the vocabulary to what reads
 * or asks for standings: the small-model extraction ([com.embabel.dice.proposition.extraction.assembly.CompactFormat])
 * asks the model for its words, and the stores read stored words back through it
 * ([com.embabel.dice.proposition.store.JsonFilePropositionRepository], the graph store, the REST
 * controller). Everything else reads the standing a proposition carries, its word and its stage, and
 * needs no vocabulary. With Spring Boot, `embabel.dice.standings.words.<word>=<stage>` declares one,
 * and an application's own bean wins.
 *
 * A word read that is not in the vocabulary is no standing: a store keeps working when a word is
 * dropped from it, and the proposition reads as one nobody said a standing for.
 *
 * @property standings the words, in the order a prompt lists them
 */
@ApiStatus.Experimental
class StandingVocabulary private constructor(
    val standings: List<PropositionStanding>,
) {

    private val byName: Map<String, PropositionStanding> = standings.associateBy { it.name }

    init {
        require(standings.isNotEmpty()) { "A standing vocabulary needs at least one word" }
        require(byName.size == standings.size) {
            "A standing vocabulary names each word once: ${standings.groupBy { it.name }.filterValues { it.size > 1 }.keys}"
        }
    }

    /**
     * The standing a word names, whatever its case and spacing ("Ruled out", "ruled-out", "RULED_OUT").
     *
     * @param word the word, as stored or as a model wrote it
     * @return the standing, or null for a word not in this vocabulary, or none
     */
    fun of(word: String?): PropositionStanding? = PropositionStanding.normalize(word)?.let(byName::get)

    /** Whether this vocabulary has [standing]'s word, on the same stage. */
    operator fun contains(standing: PropositionStanding?): Boolean =
        standing != null && byName[standing.name]?.stage == standing.stage

    /** The names of the words, in order. */
    val names: List<String> get() = standings.map { it.name }

    override fun equals(other: Any?): Boolean =
        other is StandingVocabulary && other.standings.map { it.name to it.stage } == standings.map { it.name to it.stage }

    override fun hashCode(): Int = standings.map { it.name to it.stage }.hashCode()

    override fun toString(): String = "StandingVocabulary(${standings.joinToString { "${it.word}=${it.stage.word}" }})"

    companion object {

        /**
         * The key of the Jackson attribute a reader sets to read standings with a vocabulary other than
         * [DEFAULT]: `readerFor(Proposition::class.java).withAttribute(JSON_ATTRIBUTE, vocabulary)`.
         * Without it, JSON reads mail's words.
         */
        const val JSON_ATTRIBUTE: String = "com.embabel.dice.standingVocabulary"

        /** Mail's and meetings' words: asked, proposed, under review (open), agreed, done, fact (settled), declined (rejected). */
        @JvmField
        val DEFAULT: StandingVocabulary = StandingVocabulary(
            listOf(
                PropositionStanding.ASKED,
                PropositionStanding.PROPOSED,
                PropositionStanding.AGREED,
                PropositionStanding.DECLINED,
                PropositionStanding.UNDER_REVIEW,
                PropositionStanding.DONE,
                PropositionStanding.FACT,
            ),
        )

        /**
         * A vocabulary of these words.
         *
         * @param standings the words, each named once
         * @return the vocabulary
         */
        @JvmStatic
        fun of(standings: List<PropositionStanding>): StandingVocabulary = StandingVocabulary(standings.toList())

        /** A vocabulary of these words. */
        @JvmStatic
        fun of(vararg standings: PropositionStanding): StandingVocabulary = of(standings.toList())

        /**
         * A vocabulary of words and their stages, in the map's order, with no descriptions.
         *
         * @param stages each word and its stage
         * @return the vocabulary
         */
        @JvmStatic
        fun fromStages(stages: Map<String, StandingStage>): StandingVocabulary =
            of(stages.map { (word, stage) -> PropositionStanding(word, stage) })
    }
}

/**
 * Reads a standing from JSON as leniently as [StandingVocabulary.of], with the vocabulary the reader
 * sets under [StandingVocabulary.JSON_ATTRIBUTE], else [StandingVocabulary.DEFAULT]. A word the
 * vocabulary does not know (one written by a later version, or dropped from the vocabulary) reads as
 * null, unsaid, so one proposition cannot stop a store from opening; the graph store reads its node
 * property the same way.
 */
internal class StoredStandingDeserializer : ValueDeserializer<PropositionStanding?>() {
    override fun deserialize(p: JsonParser, ctxt: DeserializationContext): PropositionStanding? =
        ((ctxt.getAttribute(StandingVocabulary.JSON_ATTRIBUTE) as? StandingVocabulary) ?: StandingVocabulary.DEFAULT)
            .of(p.valueAsString)
}
