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
package com.embabel.dice.common

/**
 * Well-known metadata keys used by DICE for values cached on a proposition's metadata map.
 *
 * Keys follow the `dice.<area>.<name>` convention so that DICE-owned metadata never
 * collides with consumer-supplied keys.
 */
object DiceMetadataKeys {

    /**
     * Cached trust score for a proposition — a `Double` in `[0.0, 1.0]` produced by a `TrustScorer`.
     *
     * It's a cache: a content revision (`withText` / `withConfidence`) re-anchors the decay clock but
     * does not clear this key, so the score can briefly outlive the content it was computed for. That's
     * self-healing — the reviser re-scores on the next merge/reinforce — and trust is advisory, so a
     * momentarily stale value is harmless rather than wrong.
     */
    const val TRUST_SCORE = "dice.trust.score"

    /**
     * Human-readable reason a proposition was quarantined due to schema drift.
     *
     * The presence of this key (alongside `PropositionStatus.QUARANTINED`) means the proposition was
     * quarantined by a drift policy. Cleared when the proposition is released via `releaseFromQuarantine`.
     */
    const val QUARANTINE_REASON = "dice.metamodel.quarantine.reason"

    /**
     * When a stored claim's text, mentions or confidence last changed. The value is the time as
     * ISO-8601 text.
     *
     * The entry is written only when one of those values actually changes on a stored claim. The
     * reviser's merge, a reinforcement and a contradiction write it when they change the confidence.
     * A new claim has no entry: a draft, a draft copy with a new id and the consolidator's merge all
     * start without one. A caller that replaces the metadata map drops it, and the claim then reads
     * as not revised. `Proposition.lastContentRevision` reads this entry.
     */
    const val CONTENT_REVISED = "dice.content.revised"

    /**
     * The ids of stored propositions that the reviser judged similar to this one, as a list of
     * strings, most similar first.
     *
     * A similar claim is a different claim on the same topic ("The meeting moved to Tuesday" and
     * "The meeting is on Monday"), so the reviser stores it as a proposition of its own and links it
     * here instead of folding it into the stored one. The link is written on the new proposition
     * only; the stored ones are left unchanged. To gather a proposition's similar claims, read this
     * entry and look the ids up.
     */
    const val SIMILAR_TO = "dice.revision.similarTo"
}
