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

import com.embabel.agent.core.ContextId
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonProperty
import java.time.Instant

/**
 * Composite key for per-source analysis bookmarks within a [ContextId].
 */
data class BookmarkKey(
    @get:JsonProperty("contextId")
    val contextId: ContextId,
    val sourceId: String,
) {

    /** [contextId] as a plain string, for Java callers. */
    @get:JsonIgnore
    val contextIdValue: String get() = contextId.value

    companion object {
        /**
         * Builds a key from a plain context id string. Java uses this, because it cannot call the constructor.
         *
         * @param contextIdValue The context the bookmark belongs to.
         * @param sourceId The incremental source.
         * @return The key.
         * @throws IllegalArgumentException if contextIdValue is blank
         */
        @JvmStatic
        fun of(contextIdValue: String, sourceId: String): BookmarkKey =
            BookmarkKey(ContextId(contextIdValue), sourceId)
    }
}

/**
 * Composite key for content-hash deduplication within a [ContextId].
 */
data class HashKey(
    @get:JsonProperty("contextId")
    val contextId: ContextId,
    val contentHash: String,
) {

    /** [contextId] as a plain string, for Java callers. */
    @get:JsonIgnore
    val contextIdValue: String get() = contextId.value

    override fun toString(): String =
        "HashKey(contextId=$contextId, contentHash=${contentHash.take(8)}…)"

    companion object {
        /**
         * Builds a key from a plain context id string. Java uses this, because it cannot call the constructor.
         *
         * @param contextIdValue The context the hash belongs to.
         * @param contentHash The hash of the content.
         * @return The key.
         * @throws IllegalArgumentException if contextIdValue is blank
         */
        @JvmStatic
        fun of(contextIdValue: String, contentHash: String): HashKey =
            HashKey(ContextId(contextIdValue), contentHash)
    }
}

/**
 * Resume marker for incremental source analysis within a [ContextId].
 *
 * When [AbstractIncrementalAnalyzer] processes a growing source (conversation,
 * message stream, log tail), it cannot re-read from the beginning each time.
 * After each successful window it records an [AnalysisBookmark] so the next
 * invocation knows how far analysis has progressed for that [BookmarkKey].
 *
 * [endIndex] is the exclusive upper bound of items already incorporated into a
 * processed window. The analyzer uses it to:
 * - compute how many new items have arrived since the last run ([WindowConfig.triggerInterval])
 * - start the next window with optional overlap ([WindowConfig.overlapSize]) for LLM context
 *
 * Bookmarks complement content-hash deduplication ([ChunkHistoryStore.isProcessed]).
 * For incremental analysis the hash names one batch of one source, from the batch's
 * chunk id and the window text, so it stops the same batch being
 * processed twice. The bookmark stops the analyzer re-scanning from index zero when
 * new items append to the same source.
 *
 * Cleared by [ChunkHistoryStore.clearByContext] when a session or tenant ends.
 *
 * @property sourceId Identifier of the incremental source (e.g. conversation id)
 * @property endIndex Exclusive index of the last analyzed item in the source sequence
 * @property processedAt When this bookmark was last updated
 */
data class AnalysisBookmark(
    val sourceId: String,
    val endIndex: Int,
    val processedAt: Instant,
)

/**
 * Record of a processed chunk, keyed by [BookmarkKey] and [HashKey].
 */
data class ProcessedChunkRecord(
    val bookmarkKey: BookmarkKey,
    val hashKey: HashKey,
    val startIndex: Int,
    val endIndex: Int,
    val processedAt: Instant,
) {
    init {
        require(bookmarkKey.contextId == hashKey.contextId) {
            "bookmarkKey and hashKey must share the same contextId"
        }
    }

    @get:JsonProperty("contextId")
    val contextId: ContextId get() = bookmarkKey.contextId

    /** [contextId] as a plain string, for Java callers. */
    @get:JsonIgnore
    val contextIdValue: String get() = contextId.value

    val sourceId: String get() = bookmarkKey.sourceId
    val contentHash: String get() = hashKey.contentHash

    override fun toString(): String =
        "ProcessedChunkRecord(bookmarkKey=$bookmarkKey, hashKey=$hashKey, " +
            "startIndex=$startIndex, endIndex=$endIndex, processedAt=$processedAt)"
}

/**
 * Configuration for windowed processing.
 */
data class WindowConfig(
    /**
     * The most items one window reads, counting the earlier items shown as context and the new
     * ones together. When the batch of new items and the earlier items do not both fit, fewer
     * earlier items are shown; the batch itself is never cut to make room for them.
     */
    val windowSize: Int = 20,

    /**
     * How many earlier items a window shows for context before its new items. They are context
     * only, so nothing is extracted from them a second time.
     */
    val overlapSize: Int = 2,

    /**
     * How many new items must arrive before a window is analysed. It is also how many new items
     * each window reads, capped at [windowSize]. When this is larger than [windowSize], each event
     * reads [windowSize] new items, and the next event runs once [triggerInterval] items are waiting
     * again, counting the ones left over.
     *
     * With 0, any call analyses what is waiting, up to [windowSize] items at a time. A known limit
     * of that setting: the batch then depends on how many items were there, so a retry after a
     * failed save over a source that has grown reads a longer batch under the same chunk id, and a
     * fact the failed attempt saved counts again. The same happens if this value or [windowSize]
     * changes between a failed attempt and its retry.
     */
    val triggerInterval: Int = 4,
)
