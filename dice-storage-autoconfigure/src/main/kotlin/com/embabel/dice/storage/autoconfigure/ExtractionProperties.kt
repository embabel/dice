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
package com.embabel.dice.storage.autoconfigure

import com.embabel.dice.proposition.extraction.assembly.CompactFormat
import com.embabel.dice.proposition.extraction.assembly.ExtractionAssembly
import com.embabel.dice.proposition.extraction.assembly.PerTurnUnits
import jakarta.validation.Valid
import jakarta.validation.constraints.Min
import org.jetbrains.annotations.ApiStatus
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.validation.annotation.Validated

/**
 * Which extraction assembly the application uses, and how it is tuned.
 *
 * `embabel.dice.extraction.assembly` picks one of the well-known assemblies: `default` (how Dice has
 * always extracted) or `small-model` (for small local models). [PropositionExtractionAutoConfiguration]
 * builds its strategies as beans an application can replace one by one. When
 * `embabel.dice.extraction.llm` names a model, it also builds an `LlmPropositionExtractor` with that
 * assembly, after checking the model's service meets what the assembly requires.
 */
@ApiStatus.Experimental
@ConfigurationProperties(prefix = DicePropertyPrefixes.EXTRACTION)
@Validated
data class ExtractionProperties(
    /** The well-known assembly to build. */
    val assembly: Assembly = Assembly.DEFAULT,

    /**
     * The model the autoconfigured extractor asks, by name. Unset, no extractor bean is built: the
     * application builds its own, and can take the assembly bean for it.
     */
    val llm: String? = null,

    /**
     * Whether startup fails when the model's service does not declare what the assembly requires
     * (native structured output for `small-model`). Turn off only for a service that supports it
     * without declaring it.
     */
    val verifyRequirements: Boolean = true,

    /** The checks each proposition must pass; each unset one follows the assembly. */
    val checks: ChecksProperties = ChecksProperties(),

    /**
     * How the small-model assembly is tuned; read only when [assembly] is `small-model`. Its limits are
     * validated whichever assembly is picked (`@Valid`, without which nested constraints are not checked).
     */
    @field:Valid
    val smallModel: SmallModelProperties = SmallModelProperties(),
) {

    /** The well-known assemblies. */
    enum class Assembly {
        /** [ExtractionAssembly.DEFAULT]. */
        DEFAULT,

        /** [ExtractionAssembly.SMALL_MODEL], tuned by [SmallModelProperties]. */
        SMALL_MODEL,
    }

    /**
     * The built-in checks. Unset, each is on for `small-model` and off for `default`, so the default
     * assembly stays as it was unless one is turned on.
     */
    data class ChecksProperties(
        /** Whether each grounding must be the unit's own words. */
        val groundingInSource: Boolean? = null,

        /** Whether every number in a proposition must be in the unit or the turns shown before it. */
        val numbersInSource: Boolean? = null,
    )

    /** The small-model assembly's settings; each defaults to [ExtractionAssembly.smallModel]'s. */
    data class SmallModelProperties(
        /** Turns shown before each turn, for sense. */
        @field:Min(0)
        val turnsBefore: Int = PerTurnUnits.DEFAULT_TURNS_BEFORE,

        /** The most characters of each earlier turn shown. */
        @field:Min(1)
        val earlierChars: Int = PerTurnUnits.DEFAULT_EARLIER_CHARS,

        /** The most propositions kept from one turn. */
        @field:Min(1)
        val maxPropositions: Int = CompactFormat.DEFAULT_MAX_PROPOSITIONS,

        /** The most tokens of one answer, unless the model options set a limit. */
        @field:Min(1)
        val maxTokens: Int = ExtractionAssembly.SMALL_MODEL_MAX_TOKENS,

        /**
         * The language propositions are written in, such as "German". Unset, the source's: the
         * `language` prompt variable when the caller sets it, else the language of the text.
         */
        val language: String? = null,
    )
}
