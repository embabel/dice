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
 * @property text what the turn says
 * @property speaker who wrote or said it, as the source names them, or null when the source does not say
 */
@ApiStatus.Experimental
data class Turn(
    val text: String,
    val speaker: String? = null,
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
 */
@ApiStatus.Experimental
data class ExtractionUnit(
    val text: String,
    val speaker: String? = null,
    val earlier: List<Turn> = emptyList(),
    val index: Int = 0,
    val count: Int = 1,
) {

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
     * @return the units, in order; never empty for a chunk with text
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
 * A turn with no text is no unit of its own, and is not shown before others. A chunk in which no turns
 * are found is one unit, as with [ExtractionUnitStrategy.WHOLE_CHUNK].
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
        val turns = reader.turns(chunk)?.filter { it.text.isNotBlank() }
        if (turns.isNullOrEmpty()) return listOf(ExtractionUnit.of(chunk))
        return turns.mapIndexed { i, turn ->
            ExtractionUnit(
                text = turn.text,
                speaker = turn.speaker,
                earlier = turns.subList(maxOf(0, i - turnsBefore), i).map { it.copy(text = shortened(it.text)) },
                index = i,
                count = turns.size,
            )
        }
    }

    private fun shortened(text: String): String {
        if (text.length <= earlierChars) return text
        val cut = text.take(earlierChars)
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
         * [Turn]s, or of maps with a "text" and an optional "speaker".
         */
        @JvmStatic
        val METADATA: TurnReader = TurnReader { chunk ->
            (chunk.metadata[ConversationChunks.TURNS_KEY] as? List<*>)?.mapNotNull { item ->
                when (item) {
                    is Turn -> item
                    is Map<*, *> -> (item["text"] as? String)?.let { Turn(it, item["speaker"] as? String) }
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
     * the turns themselves, so a per-turn extraction finds them exactly.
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
            metadata = metadata + (TURNS_KEY to turns.map { linkedMapOf("speaker" to it.speaker, "text" to it.text) }),
        )
}
