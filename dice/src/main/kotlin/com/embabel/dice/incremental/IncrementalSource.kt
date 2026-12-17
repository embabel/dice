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
package com.embabel.dice.incremental

/**
 * Represents a source of items that grows over time.
 * Used for incremental processing of conversations, listening history, etc.
 *
 * The source provides indexed access to items, allowing windowed processing
 * with overlap for context preservation.
 *
 * @param T The type of items in the source
 */
interface IncrementalSource<T> {

    /**
     * Unique identifier for this source.
     * Used to track processing history across sessions.
     */
    val id: String

    /**
     * Current number of items in the source.
     */
    val size: Int

    /**
     * Get items in the specified range.
     *
     * @param start Start index (inclusive)
     * @param end End index (exclusive)
     * @return List of items in the range
     */
    fun getItems(start: Int, end: Int): List<T>

    /**
     * Stable id of the item at [index], counted from the start of the source.
     *
     * The analyzer labels each window item with this id, so the same item gets the same id in
     * every window that holds it. Override it when items carry their own ids, such as message
     * ids, so an item keeps its id even if the source is rebuilt in another order. The id must
     * not be blank. It must differ from every other item's id in the whole source, not only in
     * the same window, and it must stay the same for the same item over time. If a later item
     * reuses an earlier item's id, their evidence is silently merged.
     *
     * The item at an index should not change during one analysis call. The analyzer reads bodies
     * and ids in separate calls, so after reading the ids it reads the window again and checks that
     * the size and the bodies are still the same. If the source changed, it reads again, and if
     * the source keeps changing it skips the window for that call without recording it. A source
     * that changes and then changes back between those two reads is not caught, so a source that
     * can reorder its items should still keep the order stable while it is being read.
     *
     * @param index Position of the item in the source, starting at 0.
     * @return The item's id. The default is the source id, `#`, and [index].
     */
    fun itemId(index: Int): String = "$id#$index"
}

/**
 * Formats items from an IncrementalSource into text for processing.
 *
 * @param T The type of items to format
 */
interface IncrementalSourceFormatter<T> {

    /**
     * Format a list of items into text suitable for proposition extraction.
     *
     * @param items The items to format
     * @return Formatted text representation
     */
    fun format(items: List<T>): String
}

/**
 * Marks a formatter that is happy to format one item at a time, so the analyzer can build a
 * labelled window and say which item each fact came from.
 *
 * The analyzer then calls [IncrementalSourceFormatter.format] once per item, writes a
 * `--- item N ---` line before each one, and lists the items in the chunk metadata. Any formatter
 * without this marker is called once with the whole window and gets its text back unchanged, as
 * it always was, because a formatter that joins items and an extractor that splits on the join
 * would otherwise lose the join.
 *
 * The built-in [MessageFormatter] is treated this way without carrying the marker, so its public
 * type stays as it was.
 */
internal interface ItemwiseFormatter
