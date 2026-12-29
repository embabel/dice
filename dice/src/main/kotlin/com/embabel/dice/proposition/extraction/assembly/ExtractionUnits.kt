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

import com.embabel.agent.rag.model.Chunk
import com.embabel.dice.common.support.diceJsonMapper
import org.jetbrains.annotations.ApiStatus

/**
 * One turn of a conversation: what one speaker wrote or said, in one go.
 *
 * A turn marked [contextOnly] is one the caller has already extracted: it is shown before later turns,
 * so they make sense, but nothing is extracted from it again. An application that extracts a thread
 * each time a message arrives marks the messages it has seen as context only, and so asks the model
 * about the new message alone.
 *
 * @property text what the turn says
 * @property speaker who wrote or said it, as the source names them, or null when the source does not say
 * @property id the caller's id for the turn, such as a message id, given back on what is extracted from it
 * @property contextOnly true when the turn is shown for sense only and nothing is extracted from it
 */
@ApiStatus.Experimental
data class Turn @JvmOverloads constructor(
    val text: String,
    val speaker: String? = null,
    val id: String? = null,
    val contextOnly: Boolean = false,
)

/**
 * What the model is asked about in one call: the text it extracts from, and the turns just before it,
 * given only so it can make sense of that text.
 *
 * "21 March it is" agrees to nothing on its own; with the turn before it ("Can we move the meeting to
 * 21 March?") it agrees to the move. A unit carries those earlier turns so the prompt can show them
 * and the checks can accept what they hold, while the propositions are taken from [text] alone.
 *
 * @property text the text propositions are extracted from
 * @property speaker who wrote [text], when it is a turn and the source says
 * @property earlier the turns before [text], oldest first, for sense only
 * @property index the place of this unit among the units of its chunk, from 0
 * @property count how many units its chunk was split into
 * @property turnIndex the place of the turn [text] is among the turns its chunk's reader found, from 0,
 *   counting blank and context-only turns; null when the unit is no turn
 * @property turnId the caller's id for that turn ([Turn.id]), if it has one
 */
@ApiStatus.Experimental
data class ExtractionUnit(
    val text: String,
    val speaker: String? = null,
    val earlier: List<Turn> = emptyList(),
    val index: Int = 0,
    val count: Int = 1,
    val turnIndex: Int? = null,
    val turnId: String? = null,
) {

    /**
     * Where what is extracted from this unit came from, as proposition metadata: [TURN_INDEX_KEY] and
     * [TURN_ID_KEY], each only when known. Empty for a unit that is no turn, so a whole-chunk
     * extraction adds nothing.
     */
    val provenance: Map<String, Any>
        get() = buildMap {
            turnIndex?.let { put(TURN_INDEX_KEY, it) }
            turnId?.let { put(TURN_ID_KEY, it) }
        }

    /**
     * The unit as JSON for a prompt: `{"earlier": [{"speaker": …, "text": …}], "turn": {"speaker": …, "text": …}}`.
     *
     * The text goes to the model as data in a JSON string, so nothing written in it can end the data or
     * read as an instruction. Every `<` is written as `\u003c`, so not even a tag of the prompt's own can
     * appear in it.
     */
    val json: String
        get() = MAPPER.writeValueAsString(
            linkedMapOf(
                "earlier" to earlier.map { turnMap(it.speaker, it.text) },
                "turn" to turnMap(speaker, text),
            ),
        ).replace("<", "\\u003c")

    /** [text] and the text of every [earlier] turn, for a check that accepts what the earlier turns hold. */
    val textWithEarlier: String
        get() = (earlier.map { it.text } + text).joinToString("\n")

    private fun turnMap(speaker: String?, text: String): Map<String, String> =
        if (speaker == null) linkedMapOf("text" to text) else linkedMapOf("speaker" to speaker, "text" to text)

    companion object {
        private val MAPPER = diceJsonMapper()

        /** Metadata key for [turnIndex] on each proposition extracted from a turn. */
        const val TURN_INDEX_KEY: String = "dice.turn.index"

        /** Metadata key for [turnId] on each proposition extracted from a turn that has an id. */
        const val TURN_ID_KEY: String = "dice.turn.id"

        /**
         * The whole of a chunk as one unit, with nothing before it.
         *
         * @param chunk the chunk
         * @return a unit holding the chunk's text
         */
        @JvmStatic
        fun of(chunk: Chunk): ExtractionUnit = ExtractionUnit(text = chunk.text)
    }
}

/**
 * How a chunk is split into the units the model is asked about, one call each.
 *
 * Why this is a strategy: a large model reads a whole chunk of a conversation and keeps track of who
 * said what. A small one (a few billion parameters, run locally) loses track over a long chunk: it
 * mixes turns up, takes what one speaker proposed as what another agreed, and its answer grows long
 * enough to be slow. Asking it about one turn at a time, with the turns before it for sense, keeps
 * each prompt and answer short and each proposition tied to one turn's words.
 */
@ApiStatus.Experimental
fun interface ExtractionUnitStrategy {

    /**
     * Splits a chunk into units.
     *
     * @param chunk the chunk being extracted
     * @return the units, in order; empty only when there is nothing to extract, as when every turn is
     *   context only
     */
    fun units(chunk: Chunk): List<ExtractionUnit>

    companion object {

        /** The whole chunk is one unit: how Dice has always extracted. */
        @JvmField
        val WHOLE_CHUNK: ExtractionUnitStrategy = ExtractionUnitStrategy { listOf(ExtractionUnit.of(it)) }

        /**
         * One unit per turn, each with up to [turnsBefore] turns before it for sense, each of those cut to
         * about [earlierChars] characters.
         *
         * @param turnsBefore how many turns before each one are shown with it
         * @param earlierChars the most characters of each earlier turn shown; a longer one is cut at a word
         * @param reader how the turns of a chunk are found
         * @return the strategy
         */
        @JvmStatic
        @JvmOverloads
        fun perTurn(
            turnsBefore: Int = PerTurnUnits.DEFAULT_TURNS_BEFORE,
            earlierChars: Int = PerTurnUnits.DEFAULT_EARLIER_CHARS,
            reader: TurnReader = TurnReader.DEFAULT,
        ): ExtractionUnitStrategy = PerTurnUnits(turnsBefore, earlierChars, reader)
    }
}

/**
 * One unit per turn of the chunk, as [reader] finds them, each with up to [turnsBefore] turns before it.
 * A turn with no text is no unit of its own, and is not shown before others. A [Turn.contextOnly] turn is
 * shown before others but is no unit of its own. A chunk in which no turns are found is one unit, as with
 * [ExtractionUnitStrategy.WHOLE_CHUNK]; one whose turns are all context only has no units.
 *
 * @property turnsBefore how many turns before each one are shown with it, for sense
 * @property earlierChars the most characters of each earlier turn shown; a longer one is cut at a word and ends in "…"
 * @property reader how the turns of a chunk are found
 */
@ApiStatus.Experimental
data class PerTurnUnits(
    val turnsBefore: Int = DEFAULT_TURNS_BEFORE,
    val earlierChars: Int = DEFAULT_EARLIER_CHARS,
    val reader: TurnReader = TurnReader.DEFAULT,
) : ExtractionUnitStrategy {

    init {
        require(turnsBefore >= 0) { "turnsBefore must not be negative" }
        require(earlierChars > 0) { "earlierChars must be positive" }
    }

    override fun units(chunk: Chunk): List<ExtractionUnit> {
        val found = reader.turns(chunk)
        if (found.isNullOrEmpty()) return listOf(ExtractionUnit.of(chunk))
        val turns = found.withIndex().filter { it.value.text.isNotBlank() }
        val asked = turns.indices.filter { !turns[it].value.contextOnly }
        return asked.mapIndexed { n, i ->
            val (turnIndex, turn) = turns[i]
            ExtractionUnit(
                text = turn.text,
                speaker = turn.speaker,
                earlier = turns.subList(maxOf(0, i - turnsBefore), i).map { shortened(it.value) },
                index = n,
                count = asked.size,
                turnIndex = turnIndex,
                turnId = turn.id,
            )
        }
    }

    /** An earlier turn as shown: its speaker and its text, cut to [earlierChars]. */
    private fun shortened(turn: Turn): Turn = Turn(shortened(turn.text), turn.speaker)

    private fun shortened(text: String): String {
        if (text.length <= earlierChars) return text
        // Never between the two halves of a character outside the Basic Multilingual Plane, such as an emoji.
        val cut = text.take(if (Character.isLowSurrogate(text[earlierChars])) earlierChars - 1 else earlierChars)
        val atWord = cut.substringBeforeLast(' ').takeIf { it.isNotBlank() } ?: cut
        return "$atWord …"
    }

    companion object {
        /** The turns shown before each: two is enough for "21 March it is" to find what it answers. */
        const val DEFAULT_TURNS_BEFORE: Int = 2

        /** Characters of each earlier turn shown: enough for its point, little enough to keep the prompt short. */
        const val DEFAULT_EARLIER_CHARS: Int = 600
    }
}

/**
 * Finds the turns of a conversation in a chunk.
 *
 * Why this is a strategy: Dice takes text, and a conversation reaches it in more than one shape. A
 * caller that has the turns can put them in the chunk's metadata ([ConversationChunks]); text marked
 * the way Dice's own guidance describes (`--- message N (USER) ---`) can be split on its markers; an
 * application with its own layout supplies its own reader.
 */
@ApiStatus.Experimental
fun interface TurnReader {

    /**
     * The turns of a chunk.
     *
     * @param chunk the chunk
     * @return its turns in order, or null when this reader finds none in it
     */
    fun turns(chunk: Chunk): List<Turn>?

    /**
     * This reader, then [other] for a chunk this one finds no turns in.
     *
     * @param other the reader to ask next
     * @return a reader that asks both, in that order
     */
    fun orElse(other: TurnReader): TurnReader = TurnReader { chunk -> turns(chunk) ?: other.turns(chunk) }

    companion object {

        /**
         * The turns a caller put in the chunk's metadata under [ConversationChunks.TURNS_KEY]: a list of
         * [Turn]s, or of maps with a "text" and an optional "speaker", "id" and "contextOnly" (true, or
         * "true").
         */
        @JvmStatic
        val METADATA: TurnReader = TurnReader { chunk ->
            (chunk.metadata[ConversationChunks.TURNS_KEY] as? List<*>)?.mapNotNull { item ->
                when (item) {
                    is Turn -> item
                    is Map<*, *> -> (item["text"] as? String)?.let { text ->
                        Turn(
                            text = text,
                            speaker = item["speaker"] as? String,
                            id = item["id"]?.toString(),
                            contextOnly = item["contextOnly"].let { it == true || it == "true" },
                        )
                    }
                    else -> null
                }
            }?.takeIf { it.isNotEmpty() }
        }

        private val MARKER = Regex("""^\s*---\s*message\s+\d+\s*(?:\(([^)]*)\))?\s*---\s*$""", setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE))

        /**
         * Blocks that start with a `--- message N (SPEAKER) ---` line, as Dice's extraction guidance
         * describes; the text in the brackets, if any, is the speaker. Text before the first marker is
         * no turn.
         */
        @JvmStatic
        val MARKERS: TurnReader = TurnReader { chunk ->
            val found = MARKER.findAll(chunk.text).toList()
            if (found.isEmpty()) {
                null
            } else {
                found.mapIndexed { i, marker ->
                    val end = found.getOrNull(i + 1)?.range?.first ?: chunk.text.length
                    Turn(
                        text = chunk.text.substring(marker.range.last + 1, end).trim(),
                        speaker = marker.groupValues[1].trim().ifEmpty { null },
                    )
                }
            }
        }

        /** [METADATA], then [MARKERS]. */
        @JvmStatic
        val DEFAULT: TurnReader = METADATA.orElse(MARKERS)
    }
}

/**
 * Builds a chunk of a conversation that carries its turns, for [TurnReader.METADATA].
 */
@ApiStatus.Experimental
object ConversationChunks {

    /** The metadata key the turns are kept under. */
    const val TURNS_KEY: String = "dice.turns"

    /**
     * A chunk whose text is the turns as "speaker: text", a blank line apart, and whose metadata holds
     * the turns themselves, so a per-turn extraction finds them exactly, with their ids and context-only
     * marks.
     *
     * @param turns the turns, oldest first
     * @param parentId the id of the source the chunk is from
     * @param metadata more metadata for the chunk
     * @return the chunk
     */
    @JvmStatic
    @JvmOverloads
    fun of(turns: List<Turn>, parentId: String, metadata: Map<String, Any?> = emptyMap()): Chunk =
        Chunk.create(
            text = turns.joinToString("\n\n") { if (it.speaker == null) it.text else "${it.speaker}: ${it.text}" },
            parentId = parentId,
            metadata = metadata + (TURNS_KEY to turns.map(::turnMap)),
        )

    private fun turnMap(turn: Turn): Map<String, Any?> = linkedMapOf<String, Any?>("speaker" to turn.speaker, "text" to turn.text).apply {
        turn.id?.let { put("id", it) }
        if (turn.contextOnly) put("contextOnly", true)
    }
}
