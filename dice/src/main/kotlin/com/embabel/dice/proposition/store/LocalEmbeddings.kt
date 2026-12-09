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
package com.embabel.dice.proposition.store

import com.embabel.common.ai.model.EmbeddingService
import com.embabel.dice.proposition.Proposition
import com.embabel.dice.proposition.ReembedAttempt
import com.embabel.dice.proposition.reembed
import com.embabel.dice.proposition.startingAt
import org.slf4j.Logger

/*
 * The vector handling the in-memory and JSON stores share: both keep their vectors in a map beside
 * the propositions, so a proposition kept without a vector is simply one with no entry there.
 */

/**
 * The vector a save stores for [proposition].
 *
 * Without [keepUnembedded] a failure of the service propagates, and the save changes nothing. With
 * it, any [Exception] from the service is logged and gives null, so the proposition is stored
 * without a vector and waits for [com.embabel.dice.proposition.PropositionRepository.embedMissing].
 * An [Error] propagates either way.
 */
internal fun EmbeddingService.vectorForSave(proposition: Proposition, keepUnembedded: Boolean, logger: Logger): FloatArray? {
    if (!keepUnembedded) return embed(proposition.text)
    return try {
        embed(proposition.text)
    } catch (e: Exception) {
        if (e is InterruptedException) {
            Thread.currentThread().interrupt()
            throw e
        }
        logger.warn(
            "Could not embed proposition {}; it is stored without a vector until embedMissing embeds it: {}",
            proposition.id,
            e.toString(),
        )
        null
    }
}

/**
 * Records what a save leaves as [proposition]'s vector, given the text it replaced. A failed embed
 * of new text drops the old text's vector, which would otherwise answer searches for words the
 * proposition no longer says, and would hide it from [embedWaiting]. Unchanged text keeps its
 * vector, which still answers for it.
 */
internal fun MutableMap<String, FloatArray>.recordSaved(proposition: Proposition, previousText: String?, vector: FloatArray?) {
    when {
        vector != null -> this[proposition.id] = vector
        previousText != proposition.text -> remove(proposition.id)
    }
}

/**
 * One embedMissing pass: embeds each of [propositions] that has no entry in [embeddings], starting
 * at [resumeFromId]. A vector is stored under [lock], and only while the proposition still holds the
 * text it was embedded for and has no vector yet.
 */
internal fun embedWaiting(
    propositions: Collection<Proposition>,
    embeddings: MutableMap<String, FloatArray>,
    lock: Any,
    resumeFromId: String?,
    embedder: EmbeddingService,
    current: (String) -> Proposition?,
): ReembedAttempt {
    val waiting = propositions.filter { it.id !in embeddings }.startingAt(resumeFromId) { it.id }
    return reembed(waiting) { proposition ->
        val vector = embedder.embed(proposition.text)
        synchronized(lock) {
            if (current(proposition.id)?.text == proposition.text) embeddings.putIfAbsent(proposition.id, vector)
        }
    }
}
