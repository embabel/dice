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
import com.embabel.dice.common.ContentHasher
import com.embabel.dice.common.SourceAnalysisContext
import com.embabel.dice.common.support.Sha256ContentHasher
import org.slf4j.LoggerFactory
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import kotlin.math.max
import kotlin.math.min

/**
 * Handy base implementation of [IncrementalAnalyzer] providing:
 * - Tracking of what's been processed to avoid re-processing
 * - Windowing with overlap to maintain context
 * - Hash-based deduplication
 *
 * Subclasses implement [processChunk] to produce their specific result type.
 *
 * @param T The type of items in the source
 * @param R The type of result produced by analysis
 * @param historyStore Tracks processing history (caller provides implementation)
 * @param formatter Formats source items to text
 * @param config Window and trigger configuration
 */
abstract class AbstractIncrementalAnalyzer<T, R>(
    protected val historyStore: ChunkHistoryStore,
    protected val formatter: IncrementalSourceFormatter<T>,
    protected val config: WindowConfig = WindowConfig(),
    protected val contentHasher: ContentHasher = Sha256ContentHasher,
) : IncrementalAnalyzer<T, R> {

    private val logger = LoggerFactory.getLogger(javaClass)

    /**
     * Process a chunk and produce a result.
     *
     * @param chunk The chunk to process
     * @param context Analysis context
     * @return The processing result
     */
    protected abstract fun processChunk(
        chunk: Chunk,
        context: SourceAnalysisContext,
    ): R

    /**
     * Called after successful processing to allow subclasses to log or post-process.
     * Default implementation does nothing.
     */
    protected open fun onProcessed(
        source: IncrementalSource<T>,
        startIndex: Int,
        endIndex: Int,
        result: R,
    ) {
        // Default: no-op
    }

    override fun analyze(
        source: IncrementalSource<T>,
        context: SourceAnalysisContext,
    ): R? {
        val lastIndex = lastIndexIfTriggered(source, context) ?: return null
        val window = prepareWindow(source, context, lastIndex) ?: return null

        val result = processChunk(window.chunk, context)
        recordWindow(source, context, window, result)
        return result
    }

    override fun analyzeNow(
        source: IncrementalSource<T>,
        context: SourceAnalysisContext,
    ): R? {
        if (source.size == 0) {
            return null
        }

        val lastBookmark = historyStore.getLastBookmark(BookmarkKey(context.contextId, source.id))
        val lastIndex = lastBookmark?.endIndex ?: 0
        val window = prepareWindow(source, context, lastIndex) ?: return null

        val result = processChunk(window.chunk, context)
        recordWindow(source, context, window, result)
        return result
    }

    /**
     * Analyses the next window like [analyze], hands the result to [store], and records the window
     * only once [store] returns. If [store] throws, nothing is recorded and the exception goes up
     * to the caller, so the next call analyses again from the same starting point. That window may
     * end later if the source has grown since. A store or window record that throws an exception
     * is logged at `error` with the source, its context and the window's item range, because a
     * window that always fails is analysed again on every call and the caller's exception need not
     * say which source it was.
     *
     * Only Kotlin code in this module can call it. The method is synthetic in bytecode, so Java
     * source cannot see it.
     *
     * @param source The source to read the next window from
     * @param context Analysis context
     * @param store Saves the result somewhere durable before the window is marked as done
     * @return The result, or null when the window was not ready or was already processed.
     */
    @JvmSynthetic
    internal fun analyzeThenRecord(
        source: IncrementalSource<T>,
        context: SourceAnalysisContext,
        store: (R) -> Unit,
    ): R? {
        val lastIndex = lastIndexIfTriggered(source, context) ?: return null
        val window = prepareWindow(source, context, lastIndex) ?: return null

        val result = processChunk(window.chunk, context)
        try {
            store(result)
        } catch (e: Exception) {
            logUnrecorded(
                source, context, window,
                "Could not store items [{}, {}) of source {} in context {}, so this call did not record the " +
                    "window as processed",
                e,
            )
            throw e
        }
        recordWindow(source, context, window, result)
        return result
    }

    /**
     * Returns the bookmark position to continue from, or null when there are not yet enough new
     * items to be worth analysing.
     */
    private fun lastIndexIfTriggered(
        source: IncrementalSource<T>,
        context: SourceAnalysisContext,
    ): Int? {
        val lastBookmark = historyStore.getLastBookmark(BookmarkKey(context.contextId, source.id))
        val lastIndex = lastBookmark?.endIndex ?: 0

        val newItemCount = source.size - lastIndex
        if (newItemCount < config.triggerInterval) {
            logger.debug(
                "Source {} has {} new items, need {} to trigger",
                source.id, newItemCount, config.triggerInterval
            )
            return null
        }
        return lastIndex
    }

    /**
     * A window that is ready to hand to [processChunk]: where it sits in the source, the hash of
     * its text, and the chunk itself.
     */
    private class PreparedWindow(
        val startIndex: Int,
        val endIndex: Int,
        val contentHash: String,
        val chunk: Chunk,
    )

    /**
     * Works out the window that starts [WindowConfig.overlapSize] items before [lastIndex], formats
     * it, and builds its chunk. Returns null when the same window was already processed.
     *
     * Each item is formatted on its own under a `--- item N ---` label line, numbered from 1
     * within the window, and items are separated by a blank line. The chunk metadata lists every
     * item under [WindowItems.METADATA_KEY] with its grounding id, its source item id and the span
     * of its formatted text, so readers never have to find items by parsing the labels.
     *
     * The already-processed check hashes the grounding ids and where each item starts and ends,
     * together with the text. A retry of the same window is skipped, while a window whose items
     * repeat earlier text at other positions, or whose text moved from one item into the next,
     * is still analysed.
     *
     * The chunk id comes from [windowChunkId] over the same key, so analysing the same window again
     * after a failed store gives the same id, and revision treats claims already stored from it as
     * a replay. A window whose text moved from one item into the next gets a new id, so a fact the
     * model names no item for counts as new evidence there.
     *
     * The bodies and ids come from [readSettledWindow], which reads the window again if the source
     * changed while it was being read.
     *
     * @param source The source to read the window from.
     * @param context The context the window is analysed in.
     * @param lastIndex The bookmark position the window continues from.
     * @return The prepared window, or null when it was already processed or the source kept
     * changing while it was read.
     * @throws IllegalArgumentException when an item id is blank or repeats within the window.
     */
    private fun prepareWindow(
        source: IncrementalSource<T>,
        context: SourceAnalysisContext,
        lastIndex: Int,
    ): PreparedWindow? {
        val read = readSettledWindow(source, lastIndex) ?: return null
        val startIndex = read.startIndex
        val endIndex = read.endIndex

        val textBuilder = StringBuilder()
        val windowItems = ArrayList<Map<String, Any>>(read.bodies.size)
        val positionOfItemId = HashMap<String, Int>()
        read.bodies.forEachIndexed { position, body ->
            val index = startIndex + position
            val itemId = read.itemIds[position]
            require(itemId.isNotBlank()) {
                "Item $index of source ${source.id} has an id that cannot name a window item: the id is blank"
            }
            positionOfItemId.put(itemId, index)?.let { earlier ->
                throw IllegalArgumentException(
                    "Item $index of source ${source.id} has an id that cannot name a window item: " +
                        "item $earlier in the same window has the id \"$itemId\""
                )
            }
            if (position > 0) textBuilder.append("\n\n")
            textBuilder.append("--- item ").append(position + 1).append(" ---\n")
            val start = textBuilder.length
            textBuilder.append(body)
            windowItems += mapOf(
                "id" to WindowItems.groundingId(context.contextId.value, source.id, itemId),
                "itemId" to itemId,
                "start" to start,
                "end" to textBuilder.length,
            )
        }
        val text = textBuilder.toString()

        val key = windowKey(windowItems, text)
        val contentHash = contentHasher.hash(key)
        if (historyStore.isProcessed(HashKey(context.contextId, contentHash))) {
            logger.debug("Content already processed (hash: {})", contentHash.take(8))
            return null
        }

        val chunk = Chunk.Companion.create(
            text = text,
            parentId = source.id,
            id = windowChunkId(context, source.id, startIndex, endIndex, key),
            metadata = mapOf(
                "source_type" to "incremental",
                "source_id" to source.id,
                "start_index" to startIndex,
                "end_index" to endIndex,
                WindowItems.METADATA_KEY to windowItems,
            )
        )
        return PreparedWindow(startIndex, endIndex, contentHash, chunk)
    }

    /**
     * The window's items as one consistent read: where the window sits, each item's formatted body
     * and each item's id, in the same order.
     */
    private class WindowRead(
        val startIndex: Int,
        val endIndex: Int,
        val bodies: List<String>,
        val itemIds: List<String>,
    )

    /**
     * Reads the bodies and ids of the window that continues from [lastIndex], and makes sure the
     * source did not change while they were read.
     *
     * The source hands out bodies and ids in separate calls, so a source that reorders itself in
     * between could pair a body with another item's id. After the ids are read, the source is read
     * again, and the read only counts if the size is the same and every item in the window is still
     * equal, or still formats to the same text. Otherwise it tries again, up to [MAX_WINDOW_READS]
     * times. If the source is still changing after that, it gives up for this call and returns null
     * without recording anything, so a later call reads the window again.
     *
     * A source that changes and then changes back between the two reads is not caught. Nothing
     * short of a snapshot from the source itself could catch that.
     *
     * @param source The source to read the window from.
     * @param lastIndex The bookmark position the window continues from.
     * @return The window's bodies and ids, or null when the source kept changing.
     */
    private fun readSettledWindow(source: IncrementalSource<T>, lastIndex: Int): WindowRead? {
        val startIndex = max(0, lastIndex - config.overlapSize)
        repeat(MAX_WINDOW_READS) { attempt ->
            val size = source.size
            val endIndex = min(size, startIndex + config.windowSize)
            logger.debug(
                "Analyzing source {} from {} to {} (size: {})",
                source.id, startIndex, endIndex, size
            )

            // A source may hand back a live view of its own list, which would change along with the
            // source. Copying it keeps the first read fixed, so the second read has something to
            // be compared against.
            val items = source.getItems(startIndex, endIndex).toList()
            val bodies = formatEach(items)
            val itemIds = bodies.indices.map { source.itemId(startIndex + it) }
            if (source.size == size) {
                // Equal items need no second formatting. Items without value equality may come
                // back as new objects on every read, so those are compared by their formatted text.
                val again = source.getItems(startIndex, endIndex)
                if (again == items || formatEach(again) == bodies) {
                    return WindowRead(startIndex, endIndex, bodies, itemIds)
                }
            }
            logger.debug(
                "Source {} changed while items [{}, {}) were read (attempt {} of {})",
                source.id, startIndex, endIndex, attempt + 1, MAX_WINDOW_READS
            )
        }
        logger.debug(
            "Source {} kept changing while its window from item {} was read, so this call skips it " +
                "and records nothing",
            source.id, startIndex
        )
        return null
    }

    /** Formats each item on its own, which is how the item appears in the window text. */
    private fun formatEach(items: List<T>): List<String> = items.map { formatter.format(listOf(it)) }

    /**
     * Builds the key that says what a window holds: each item's grounding id, length-prefixed, with
     * where the item starts and ends in the text, then the text itself.
     *
     * Both the already-processed hash and the chunk id come from this key. Without the ids, equal
     * text at other positions would look like a repeat. Without the boundaries, an edit that moves
     * text from one item into the next can leave the text and ids unchanged.
     *
     * @param windowItems The window's item entries, in order.
     * @param text The formatted text of the window.
     * @return The key.
     */
    private fun windowKey(windowItems: List<Map<String, Any>>, text: String): String {
        val key = StringBuilder()
        windowItems.forEach {
            val id = it.getValue("id") as String
            key.append(id.length).append(':').append(id)
                .append(':').append(it.getValue("start")).append(':').append(it.getValue("end")).append('\n')
        }
        return key.append(text).toString()
    }

    /**
     * Marks [window] as done in the history store and tells [onProcessed] about it.
     */
    private fun recordWindow(
        source: IncrementalSource<T>,
        context: SourceAnalysisContext,
        window: PreparedWindow,
        result: R,
    ) {
        try {
            historyStore.recordProcessed(
                ProcessedChunkRecord(
                    bookmarkKey = BookmarkKey(context.contextId, source.id),
                    hashKey = HashKey(context.contextId, window.contentHash),
                    startIndex = window.startIndex,
                    endIndex = window.endIndex,
                    processedAt = Instant.now(),
                )
            )
        } catch (e: Exception) {
            logUnrecorded(
                source, context, window,
                "Could not record items [{}, {}) of source {} in context {} as processed",
                e,
            )
            throw e
        }

        onProcessed(source, window.startIndex, window.endIndex, result)
    }

    /**
     * Logs [message] at `error` with the window's item range, the source and the context, and with
     * [failure] attached.
     *
     * The exception itself goes to the caller untouched and may not say which source it came from.
     * This line does, so a host can spot a source whose window fails on every call and choose to
     * stop asking for that source.
     */
    private fun logUnrecorded(
        source: IncrementalSource<T>,
        context: SourceAnalysisContext,
        window: PreparedWindow,
        message: String,
        failure: Exception,
    ) {
        logger.error(message, window.startIndex, window.endIndex, source.id, context.contextId.value, failure)
    }

    /**
     * Derives a chunk id from the window itself, so the same window always gets the same id.
     *
     * The id is a SHA-256 of the context, the source id, the window bounds and the window key from
     * [windowKey], shaped as a version 8 UUID. The key holds the item boundaries as well as the
     * text, so moving text from one item into the next changes the id. Each field is
     * length-prefixed so two different windows cannot run together into the same input. Strings
     * are hashed as their UTF-16 code units, because a UTF-8 encoder turns a lone surrogate into
     * `?` and two different strings would hash the same.
     *
     * @param context The context the window is analysed in.
     * @param sourceId The id of the source the window comes from.
     * @param startIndex The first item in the window.
     * @param endIndex The item after the last one in the window.
     * @param windowKey The window's item ids, item boundaries and text, from [windowKey].
     * @return The chunk id.
     */
    private fun windowChunkId(
        context: SourceAnalysisContext,
        sourceId: String,
        startIndex: Int,
        endIndex: Int,
        windowKey: String,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        // A small buffer, flushed as it fills, so hashing a large window does not copy it whole.
        val buffer = ByteBuffer.allocate(WINDOW_CHUNK_ID_BUFFER_BYTES)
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
        field(WINDOW_CHUNK_ID_VERSION)
        field(context.contextId.value)
        field(sourceId)
        field(startIndex.toString())
        field(endIndex.toString())
        field(windowKey)
        val hash = ByteBuffer.wrap(digest.digest())
        val most = (hash.long and VERSION_MASK.inv()) or VERSION_8
        val least = (hash.long and VARIANT_MASK.inv()) or VARIANT_RFC
        return UUID(most, least).toString()
    }
}

/** Bumped if the inputs to the window chunk id ever change, so old and new ids cannot clash. */
private const val WINDOW_CHUNK_ID_VERSION = "dice-incremental-window-v2"
private const val WINDOW_CHUNK_ID_BUFFER_BYTES = 8192
private const val VERSION_MASK = 0xF000L
private const val VERSION_8 = 0x8000L
private const val VARIANT_MASK = -0x4000000000000000L
private const val VARIANT_RFC = Long.MIN_VALUE

/** How many times a window is read before a source that keeps changing is left for a later call. */
private const val MAX_WINDOW_READS = 3
