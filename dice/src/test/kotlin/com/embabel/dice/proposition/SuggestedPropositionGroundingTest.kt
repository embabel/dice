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
package com.embabel.dice.proposition

import com.fasterxml.jackson.annotation.JsonPropertyDescription
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SuggestedPropositionGroundingTest {

    private val mapper = jacksonObjectMapper()

    @Test
    fun `item numbers in the payload become the grounding`() {
        val suggested = mapper.readValue<SuggestedProposition>(
            """{"text":"t","confidence":0.9,"grounding":["2"]}""",
        )

        assertEquals(listOf("2"), suggested.grounding)
    }

    @Test
    fun `a payload without grounding gives an empty list`() {
        val suggested = mapper.readValue<SuggestedProposition>("""{"text":"t","confidence":0.9}""")

        assertEquals(emptyList<String>(), suggested.grounding)
    }

    @Test
    fun `the grounding parameter describes the item labels to the model`() {
        val parameter = SuggestedProposition::class.java.declaredConstructors
            .first { c -> c.parameters.any { it.name == "grounding" } }
            .parameters.first { it.name == "grounding" }

        val description = parameter.getAnnotation(JsonPropertyDescription::class.java)

        assertNotNull(description, "grounding carries no description")
        assertTrue(description.value.contains("--- item 2 ---"), description.value)
    }
}
