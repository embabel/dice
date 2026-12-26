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

import com.embabel.agent.core.DataDictionary
import com.embabel.agent.rag.model.NamedEntityData
import com.embabel.agent.rag.model.SimpleNamedEntityData
import java.time.Instant

sealed interface SuggestedEntityResolution : Resolution<SuggestedEntity, NamedEntityData>

/**
 * No entity existed. We simply create a new entity.
 */
data class NewEntity(
    override val suggested: SuggestedEntity,
) : SuggestedEntityResolution, DiceEvent {

    override val timestamp: Instant = Instant.now()

    override val existing = null

    override val recommended: NamedEntityData = suggested.suggestedEntity

    override fun infoString(verbose: Boolean?, indent: Int): String {
        return "NewEntity(${recommended.infoString(verbose)})"
    }
}

/**
 * An existing entity was found that matches the suggested entity.
 * The recommended entity merges labels from both entities, preferring
 * the more specific type (e.g., Detective over Person).
 */
data class ExistingEntity(
    override val suggested: SuggestedEntity,
    override val existing: NamedEntityData,
) : SuggestedEntityResolution {

    /**
     * Merge labels from suggested and existing entities.
     * This ensures that if a Person is later identified as a Detective,
     * the merged entity has both labels.
     * Labels are normalized to simple names (no FQN).
     */
    override val recommended: NamedEntityData = SimpleNamedEntityData(
        id = existing.id,
        name = existing.name,
        description = existing.description ?: suggested.summary,
        labels = (existing.labels() + suggested.labels).map { it.substringAfterLast('.') }.toSet(),
        properties = existing.properties + suggested.properties,
    )

    override fun infoString(verbose: Boolean?, indent: Int): String {
        return "ExistingEntity(${existing.infoString(verbose)})"
    }
}

/**
 * A known entity that should be referenced but not updated.
 * Used for entities managed by external services (e.g., the current user)
 * that should not be modified during proposition extraction.
 *
 * Unlike [ExistingEntity], entities resolved as [ReferenceOnlyEntity] are
 * not included in [com.embabel.dice.common.EntityExtractionResult.updatedEntities].
 */
data class ReferenceOnlyEntity(
    override val suggested: SuggestedEntity,
    override val existing: NamedEntityData,
) : SuggestedEntityResolution {

    override val recommended: NamedEntityData = existing

    override fun infoString(verbose: Boolean?, indent: Int): String {
        return "ReferenceOnlyEntity(${existing.infoString(verbose)})"
    }
}

/**
 * We do not want to progress with this suggested entity.
 */
data class VetoedEntity(
    override val suggested: SuggestedEntity,
) : SuggestedEntityResolution {

    override val recommended = null

    override val existing = null

    override fun infoString(verbose: Boolean?, indent: Int): String {
        return "VetoedEntity(${suggested})"
    }
}

/**
 * Resolves entities based on existing data
 */
interface EntityResolver {

    /**
     * For each of the given entities, resolve them to either an existing entity or a new entity.
     */
    fun resolve(
        suggestedEntities: SuggestedEntities,
        schema: DataDictionary,
    ): Resolutions<SuggestedEntityResolution>

    /**
     * State this resolver remembers across calls, or null when it remembers nothing.
     * [com.embabel.dice.common.resolver.ChainedEntityResolver] restores this if a later resolver
     * throws, so a failed batch leaves no remembered matches behind.
     */
    fun rememberedState(): Any? = null

    /** Puts back the state returned by [rememberedState]. The default does nothing. */
    fun restoreRememberedState(state: Any?) {}

}
