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

import com.embabel.common.ai.model.LlmOptions
import com.embabel.common.ai.model.NativeStructuredOutputMode
import com.embabel.common.ai.model.withNativeStructuredOutput
import com.embabel.dice.common.SourceAnalysisContext
import org.jetbrains.annotations.ApiStatus

/**
 * The language the propositions are to be written in, as the prompt names it.
 *
 * Why this is a strategy: Dice's default prompt asks for English sentences, so a German or French
 * source gives English propositions, and nothing in them can be compared with the source's words. A
 * caller that knows the source's language can name it; one that does not can ask for the language of
 * the text. Dice's own prompt does not read this, so the default stays as it was.
 */
@ApiStatus.Experimental
fun interface OutputLanguage {

    /**
     * The language to name in the prompt for one unit.
     *
     * @param unit the unit being asked about
     * @param context the context of the extraction
     * @return the language as the prompt should name it ("German", "the language of the text"), or
     *   null to leave it to the template
     */
    fun languageFor(unit: ExtractionUnit, context: SourceAnalysisContext): String?

    companion object {

        /** The prompt variable a caller can set to name the source's language. */
        const val LANGUAGE_VARIABLE: String = "language"

        /** What the prompt asks for when nobody names a language. */
        const val SAME_AS_TEXT: String = "the language the text is written in"

        /** Names no language: the template's own wording stands. */
        @JvmStatic
        val UNSTATED: OutputLanguage = OutputLanguage { _, _ -> null }

        /**
         * The language of the source: the context's [LANGUAGE_VARIABLE] prompt variable when the caller
         * set it, else [SAME_AS_TEXT].
         */
        @JvmStatic
        val OF_SOURCE: OutputLanguage = OutputLanguage { _, context ->
            (context.promptVariables[LANGUAGE_VARIABLE] as? String)?.takeIf { it.isNotBlank() } ?: SAME_AS_TEXT
        }

        /**
         * Always the same language.
         *
         * @param language the language as the prompt should name it, such as "German"
         * @return the strategy
         */
        @JvmStatic
        fun fixed(language: String): OutputLanguage {
            require(language.isNotBlank()) { "language must not be blank" }
            return OutputLanguage { _, _ -> language }
        }
    }
}

/**
 * Adjusts the model options of each extraction call.
 *
 * Why this is a strategy: a small model holds to a schema reliably only when the server enforces it
 * (native structured output, which llama.cpp-based servers turn into a grammar), and a small model
 * that starts repeating itself should be stopped by a token limit rather than waited for. A large
 * hosted model needs neither, so the default leaves the options alone.
 */
@ApiStatus.Experimental
fun interface ExtractionLlmTuning {

    /**
     * The options to send.
     *
     * @param options the options the extractor was given
     * @return the options for the call
     */
    fun tune(options: LlmOptions): LlmOptions

    companion object {

        /** Leaves the options as given. */
        @JvmField
        val AS_GIVEN: ExtractionLlmTuning = ExtractionLlmTuning { it }

        /**
         * Turns native structured output on, and sets [maxTokens] when the options set no limit.
         *
         * @param maxTokens the most tokens one answer may have, unless the options already say
         * @return the strategy
         */
        @JvmStatic
        fun nativeStructuredOutput(maxTokens: Int): ExtractionLlmTuning {
            require(maxTokens > 0) { "maxTokens must be positive" }
            return ExtractionLlmTuning { options ->
                val limited = if (options.maxTokens == null) options.withMaxTokens(maxTokens) else options
                limited.withNativeStructuredOutput(NativeStructuredOutputMode.ENABLED)
            }
        }
    }
}
