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

import com.embabel.agent.rag.model.Chunk
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID

/**
 * One item of an incremental window: the id facts are grounded on, the source's own id for it,
 * and where its formatted text sits in the window text.
 *
 * It is a plain class so fields can be added later without breaking callers that construct or
 * destructure it.
 *
 * @property id The grounding id from [WindowItems.groundingId]. It is the same in every window
 * that holds the item, within one context.
 * @property itemId The id the source gave the item through [IncrementalSource.itemId].
 * @property startOffset Index in the window text where the item's formatted text starts.
 * @property endOffset Index in the window text just past the item's formatted text.
 */
class WindowItem(
    val id: String,
    val itemId: String,
    val startOffset: Int,
    val endOffset: Int,
) {

    init {
        require(startOffset in 0..endOffset) {
            "A window item needs 0 <= startOffset <= endOffset, got startOffset=$startOffset, endOffset=$endOffset"
        }
    }

    override fun equals(other: Any?): Boolean =
        other is WindowItem &&
            id == other.id &&
            itemId == other.itemId &&
            startOffset == other.startOffset &&
            endOffset == other.endOffset

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + itemId.hashCode()
        result = 31 * result + startOffset
        result = 31 * result + endOffset
        return result
    }

    override fun toString(): String =
        "WindowItem(id=$id, itemId=$itemId, startOffset=$startOffset, endOffset=$endOffset)"
}

/**
 * Reads the items of an incremental window back from its chunk, and derives the id each item's
 * facts are grounded on.
 */
object WindowItems {

    /** Chunk metadata key under which the analyzer stores the window's items. */
    const val METADATA_KEY: String = "window_items"

    /**
     * The items of [chunk] in window order, or an empty list when it did not come from an
     * incremental window or its metadata is malformed.
     *
     * Spans come only from the metadata, never from the text, because an item's own text can
     * contain a line that looks like an item label. Any entry that does not fit the window (a
     * wrong type, a span outside the text or overlapping the one before, an id that is not a
     * UUID, a blank or repeated id) makes the whole list unusable, so this returns an empty list
     * and the caller treats the chunk as one undivided text.
     *
     * @param chunk A chunk, usually one an incremental analyzer built.
     * @return The window's items, or an empty list.
     */
    @JvmStatic
    fun of(chunk: Chunk): List<WindowItem> {
        val entries = chunk.metadata[METADATA_KEY] as? List<*> ?: return emptyList()
        val items = ArrayList<WindowItem>(entries.size)
        val ids = HashSet<String>()
        val itemIds = HashSet<String>()
        var previousEnd = 0
        for (entry in entries) {
            val map = entry as? Map<*, *> ?: return emptyList()
            val id = map["id"] as? String ?: return emptyList()
            val itemId = map["itemId"] as? String ?: return emptyList()
            val start = map["start"] as? Int ?: return emptyList()
            val end = map["end"] as? Int ?: return emptyList()
            if (start < previousEnd || start > end || end > chunk.text.length) return emptyList()
            if (itemId.isBlank() || !isUuid(id)) return emptyList()
            if (!ids.add(id) || !itemIds.add(itemId)) return emptyList()
            items += WindowItem(id, itemId, start, end)
            previousEnd = end
        }
        return items
    }

    /**
     * The items of [chunk], but only when the window was built for the context [contextId].
     *
     * A window carries the grounding ids of the context it was built in. Read under any other
     * context, those ids would ground facts on items that context never saw, so this checks that
     * the chunk names its source under `source_id` as a string (a blank one is fine, because the
     * analyzer accepts a blank source id) and that every item's id is the one
     * [groundingId] gives for this context, that source and the item. If any check fails it
     * returns an empty list, and the caller treats the chunk as one undivided text, just as
     * [of] does for bad metadata.
     *
     * @param chunk A chunk, usually one an incremental analyzer built.
     * @param contextId The id value of the context the chunk is being read in.
     * @return The window's items, or an empty list.
     */
    @JvmStatic
    fun of(chunk: Chunk, contextId: String): List<WindowItem> {
        val sourceId = chunk.metadata[SOURCE_ID_KEY] as? String ?: return emptyList()
        val items = of(chunk)
        if (!items.all { it.id == groundingId(contextId, sourceId, it.itemId) }) return emptyList()
        return if (matchesText(chunk, items)) items else emptyList()
    }

    /**
     * Whether [items] still describe the window text the way the analyzer wrote it: one
     * `--- item N ---` label line right before each item's span (N counting from 1), items
     * separated by a blank line, nothing before the first label or after the last item, and a
     * count that agrees with the window's recorded `start_index` and `end_index`.
     *
     * This catches metadata that was edited or lost an entry. Without it, the surviving entries
     * would be renumbered from 1 and facts would be pinned to the wrong message.
     */
    private fun matchesText(chunk: Chunk, items: List<WindowItem>): Boolean {
        val text = chunk.text
        val startIndex = chunk.metadata["start_index"]
        val endIndex = chunk.metadata["end_index"]
        if (startIndex is Int && endIndex is Int && endIndex - startIndex != items.size) return false
        if (items.isEmpty()) return text.isEmpty()
        var labelStart = 0
        items.forEachIndexed { position, item ->
            val label = "--- item ${position + 1} ---\n"
            if (position > 0) {
                if (!text.startsWith(ITEM_SEPARATOR, labelStart)) return false
                labelStart += ITEM_SEPARATOR.length
            }
            if (!text.startsWith(label, labelStart)) return false
            if (item.startOffset != labelStart + label.length) return false
            labelStart = item.endOffset
        }
        return labelStart == text.length
    }

    /**
     * The id a fact drawn from item [itemId] of source [sourceId] is grounded on, scoped to
     * [contextId].
     *
     * It is a SHA-256 of the three values, shaped as a version 8 UUID, so the same item in the
     * same context always gets the same id and two contexts never share one. Each field is
     * length-prefixed so different values cannot run together into the same input, and strings
     * are hashed as UTF-16 code units so a lone surrogate does not collapse into `?`.
     *
     * @param contextId The context's id value.
     * @param sourceId The id of the source the item comes from.
     * @param itemId The item's id from [IncrementalSource.itemId].
     * @return The grounding id as a UUID string.
     */
    @JvmStatic
    fun groundingId(contextId: String, sourceId: String, itemId: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        // A small buffer, flushed as it fills, so hashing a long id does not copy it whole.
        val buffer = ByteBuffer.allocate(GROUNDING_ID_BUFFER_BYTES)
        fun flush() {
            digest.update(buffer.array(), 0, buffer.position())
            buffer.clear()
        }
        fun field(value: String) {
            buffer.putInt(value.length)
            value.forEach {
                if (buffer.remaining() < Char.SIZE_BYTES) flush()
                buffer.putChar(it)
            }
            flush()
        }
        field(GROUNDING_ID_VERSION)
        field(contextId)
        field(sourceId)
        field(itemId)
        val hash = ByteBuffer.wrap(digest.digest())
        val most = (hash.long and GROUNDING_VERSION_MASK.inv()) or GROUNDING_VERSION_8
        val least = (hash.long and GROUNDING_VARIANT_MASK.inv()) or GROUNDING_VARIANT_RFC
        return UUID(most, least).toString()
    }

    /**
     * Whether [value] is a UUID in the usual 8-4-4-4-12 hex form, in either case. Looser forms
     * that [UUID.fromString] would accept, such as `1-2-3-4-5`, do not count.
     *
     * @param value The text to check.
     * @return True when [value] has the canonical shape.
     */
    internal fun isUuid(value: String): Boolean =
        CANONICAL_UUID.matches(value) &&
            try {
                UUID.fromString(value)
                true
            } catch (e: IllegalArgumentException) {
                false
            }

    private val CANONICAL_UUID =
        Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
}

/** What the analyzer writes between one item's text and the next item's label. */
private const val ITEM_SEPARATOR = "\n\n"

/** Chunk metadata key under which the analyzer stores the id of the window's source. */
private const val SOURCE_ID_KEY = "source_id"

/** Bumped if the inputs to the grounding id ever change, so old and new ids cannot clash. */
private const val GROUNDING_ID_VERSION = "dice-incremental-item-v1"
private const val GROUNDING_ID_BUFFER_BYTES = 8192
private const val GROUNDING_VERSION_MASK = 0xF000L
private const val GROUNDING_VERSION_8 = 0x8000L
private const val GROUNDING_VARIANT_MASK = -0x4000000000000000L
private const val GROUNDING_VARIANT_RFC = Long.MIN_VALUE
