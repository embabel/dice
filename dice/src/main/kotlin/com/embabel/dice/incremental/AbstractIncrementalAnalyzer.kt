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
 * - A hash of each batch, so the same batch of the same source is not analysed twice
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

    companion object {

        /**
         * The chunk metadata key that holds the formatted items read before the new ones, when a
         * window has any. They are context for the extractor, not text to extract from.
         */
        const val PRECEDING_TEXT_KEY: String = "preceding_text"
    }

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

    /**
     * Analyses whatever new items are waiting, even fewer than [WindowConfig.triggerInterval], and
     * records the window before it returns. Returns null when there is nothing new, or when this
     * batch was already processed.
     *
     * A known limit: a short batch read here keeps the chunk id of the full batch that starts at
     * the same place. If facts from it are saved but the window is not recorded, a later [analyze]
     * after more items arrive reads the longer batch under that same id with different text, so a
     * fact the failed attempt saved counts once more. That takes a [processChunk] that saves on its
     * own, or saves that commit separately from the history record. A caller that saves the
     * returned result cannot hit it that way, because the window is recorded before the result
     * comes back. The built-in `IncrementalPropositionExtraction` never calls this method.
     */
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
     * to the caller, so the next call analyses again from the same starting point. The retry reads
     * the same batch of new items even if the source has grown since. A store or window record that
     * throws an exception is logged at `error` with the source, its context and the window's item
     * range, because a window that always fails is analysed again on every call and the caller's
     * exception need not say which source it was.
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
     * Works out the next window and builds its chunk. Returns null when there are no new items
     * past [lastIndex], or when this batch of this source was already processed.
     *
     * The window reads some items before [lastIndex] as well as the new items from [lastIndex] on.
     * Only the new items become the chunk text, which is what the extractor extracts from. The
     * earlier items ride along in the chunk metadata under [PRECEDING_TEXT_KEY], so the default
     * prompt can show them as context without facts from them being counted a second time.
     *
     * The new items are a batch of [WindowConfig.triggerInterval] items, capped at
     * [WindowConfig.windowSize], or with a trigger interval of 0 up to [WindowConfig.windowSize] of
     * whatever is waiting. The earlier items are up to [WindowConfig.overlapSize] of them, cut down
     * to the room the batch actually read leaves, so the window never reads more than
     * [WindowConfig.windowSize] items in all. The chunk id comes from [windowChunkId] and names the
     * batch by where it starts. So a retry of a full batch from the same bookmark reads the same
     * items under the same id even if the source has grown since, and revision sees the facts the
     * failed attempt saved as a replay. A short batch forced through [analyzeNow] does not get that
     * promise: a later retry reads a longer batch under the same id. Nor does a retry after
     * [WindowConfig.triggerInterval] or [WindowConfig.windowSize] changed, or any retry with a
     * trigger interval of 0 over a source that grew, because the batch is then a different length.
     *
     * The history store's latest bookmark decides where the batch starts. If the store hands back
     * an older bookmark than one it has already written, for example because the clock went
     * backwards and it orders records by processing time, the batch it points at is already
     * recorded and the source stays stuck there. Clearing the context's history, or fixing the
     * clock and the record order, gets it moving again.
     *
     * In the chunk metadata, `start_index` is the first new item and `context_start_index` is where
     * the earlier items begin.
     */
    private fun prepareWindow(
        source: IncrementalSource<T>,
        context: SourceAnalysisContext,
        lastIndex: Int,
    ): PreparedWindow? {
        if (lastIndex >= source.size) {
            logger.debug("Source {} has no new items after {}", source.id, lastIndex)
            return null
        }
        // The batch is a fixed number of new items, so its end does not move when the source grows
        // between a failed attempt and its retry. It is never more than triggerInterval, so the
        // trigger always has a whole batch waiting. With triggerInterval 0 it is up to windowSize
        // of whatever is there.
        val batchSize = max(
            1,
            if (config.triggerInterval > 0) {
                min(config.triggerInterval, config.windowSize)
            } else {
                config.windowSize
            },
        )
        // Work out the end first, from what is actually waiting, so a short batch leaves room for
        // earlier items. Adding to lastIndex only what is there also keeps a huge windowSize from
        // overflowing.
        val endIndex = lastIndex + min(source.size - lastIndex, batchSize)
        // The earlier items fill whatever room the batch read leaves, so the window stays in
        // windowSize.
        val overlapRead = max(
            0,
            minOf(config.overlapSize, config.windowSize - (endIndex - lastIndex), lastIndex),
        )
        val startIndex = lastIndex - overlapRead

        logger.debug(
            "Analyzing source {} from {} to {} (new items from {}, size: {})",
            source.id, startIndex, endIndex, lastIndex, source.size
        )

        val items = source.getItems(startIndex, endIndex)
        val newFrom = lastIndex - startIndex
        val precedingItems = items.subList(0, newFrom)
        val newItems = items.subList(newFrom, items.size)

        val chunkId = windowChunkId(context, source.id, lastIndex)
        // The history hash names this batch of this source through its chunk id, then covers the
        // text. A hash of text alone would skip a batch that repeats an earlier one word for word,
        // "ping" twice say, without moving the bookmark, and the source would never get past it.
        // The chunk id in front also keeps it apart from text-only hashes recorded elsewhere.
        // Each format call gets its own copy, so a formatter that changes the list it is given
        // (sorting or reversing it, say) cannot shift items between the earlier and the new text.
        val windowText = formatter.format(items.toMutableList())
        val contentHash = contentHasher.hash(chunkId + "\n" + windowText)
        if (historyStore.isProcessed(HashKey(context.contextId, contentHash))) {
            logger.debug("Batch already processed (hash: {})", contentHash.take(8))
            return null
        }

        val metadata = mutableMapOf<String, Any?>(
            "source_type" to "incremental",
            "source_id" to source.id,
            "start_index" to lastIndex,
            "end_index" to endIndex,
            "context_start_index" to startIndex,
        )
        if (precedingItems.isNotEmpty()) {
            metadata[PRECEDING_TEXT_KEY] = formatter.format(precedingItems.toMutableList())
        }
        val chunk = Chunk.Companion.create(
            text = formatter.format(newItems.toMutableList()),
            parentId = source.id,
            id = chunkId,
            metadata = metadata,
        )
        return PreparedWindow(startIndex, endIndex, contentHash, chunk)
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
     * Derives a chunk id for the batch of new items a window covers, from where that batch starts.
     *
     * A retry from the same bookmark gets the same id whatever the source looks like by then, so
     * revision sees the facts the failed attempt already saved as a replay. The id is a SHA-256 of
     * the context, the source id and the first new item's index, shaped as a version 8 UUID. Each
     * field is length-prefixed so two different batches cannot run together into the same input.
     * Strings are hashed as their UTF-16 code units, because a UTF-8 encoder turns a lone surrogate
     * into `?` and two different strings would hash the same.
     *
     * @param context The context the window is analysed in.
     * @param sourceId The id of the source the window comes from.
     * @param batchStart The index of the first new item in the window.
     * @return The chunk id.
     */
    private fun windowChunkId(
        context: SourceAnalysisContext,
        sourceId: String,
        batchStart: Int,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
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
        field(batchStart.toString())
        val hash = ByteBuffer.wrap(digest.digest())
        val most = (hash.long and VERSION_MASK.inv()) or VERSION_8
        val least = (hash.long and VARIANT_MASK.inv()) or VARIANT_RFC
        return UUID(most, least).toString()
    }
}

/** Bumped if the inputs to the window chunk id ever change, so old and new ids cannot clash. */
private const val WINDOW_CHUNK_ID_VERSION = "dice-incremental-batch-v2"
private const val WINDOW_CHUNK_ID_BUFFER_BYTES = 8192
private const val VERSION_MASK = 0xF000L
private const val VERSION_8 = 0x8000L
private const val VARIANT_MASK = -0x4000000000000000L
private const val VARIANT_RFC = Long.MIN_VALUE
