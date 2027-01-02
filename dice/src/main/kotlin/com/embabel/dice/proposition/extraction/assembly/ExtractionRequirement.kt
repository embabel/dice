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

import com.embabel.agent.spi.LlmService
import com.embabel.agent.spi.support.springai.SpringAiLlmService
import com.embabel.agent.spi.support.springai.SpringAiNativeStructuredOutputConfigurer
import org.jetbrains.annotations.ApiStatus

/**
 * What an extraction assembly needs of the model's service to work as intended.
 *
 * Why assemblies declare it: an assembly tuned for a small model relies on the server holding the
 * answer to the schema. Without that, the same prompt still runs, but a small model's answers stop
 * parsing or drift from the schema, and extraction quietly gets worse. A declared requirement lets a
 * host fail at startup with a clear message instead.
 */
@ApiStatus.Experimental
enum class ExtractionRequirement(val description: String) {

    /**
     * The model's service takes the answer's schema natively (structured output, which servers built on
     * llama.cpp turn into a grammar), so the model can write nothing else.
     */
    NATIVE_STRUCTURED_OUTPUT("native structured output (the server holding the answer to the schema)"),
    ;

    /**
     * Whether a model's service meets this requirement, as far as its declared metadata says.
     *
     * For [NATIVE_STRUCTURED_OUTPUT]: a [SpringAiLlmService] whose native support says structured output
     * is supported, or says nothing either way but has a native structured-output configurer. Any other
     * service is taken not to.
     *
     * @param llm the model's service
     * @return true when it meets this requirement
     */
    fun isMetBy(llm: LlmService<*>): Boolean = when (this) {
        NATIVE_STRUCTURED_OUTPUT -> {
            val service = llm as? SpringAiLlmService
            when (service?.nativeSupport?.structuredOutput?.supported) {
                true -> true
                false -> false
                null -> service != null && service.nativeStructuredOutputConfigurer !== SpringAiNativeStructuredOutputConfigurer.NOOP
            }
        }
    }
}

/**
 * Thrown when an extraction assembly is used with a model whose service lacks something it requires.
 *
 * @property assembly the assembly's name
 * @property model the model's name
 * @property missing what the service lacks
 */
@ApiStatus.Experimental
class UnsupportedExtractionAssemblyException(
    val assembly: String,
    val model: String,
    val missing: Set<ExtractionRequirement>,
) : IllegalStateException(
    "Extraction assembly '$assembly' requires " + missing.joinToString(" and ") { it.description } +
        ", which model '$model' does not declare. Use a model whose service supports it, " +
        "or choose another assembly.",
)
