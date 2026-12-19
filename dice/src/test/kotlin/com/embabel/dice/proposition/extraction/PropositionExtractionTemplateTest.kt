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
package com.embabel.dice.proposition.extraction

import com.embabel.agent.core.ContextId
import com.embabel.agent.core.DataDictionary
import com.embabel.agent.core.Semantics
import com.embabel.agent.core.With
import com.embabel.agent.rag.model.Chunk
import com.embabel.agent.rag.model.NamedEntity
import com.embabel.common.textio.template.JinjaProperties
import com.embabel.common.textio.template.JinjavaTemplateRenderer
import com.embabel.dice.common.KnownEntity
import com.embabel.dice.common.Relation
import com.embabel.dice.common.Relations
import com.embabel.dice.common.SchemaAdherence
import com.embabel.dice.common.SourceAnalysisContext
import com.embabel.dice.common.resolver.AlwaysCreateEntityResolver
import com.embabel.dice.incremental.AbstractIncrementalAnalyzer
import com.embabel.dice.proposition.Proposition
import com.fasterxml.jackson.annotation.JsonClassDescription
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.springframework.core.io.DefaultResourceLoader

/**
 * Tests for proposition extraction Jinja templates.
 * Uses JinjavaTemplateRenderer directly to verify template rendering without Spring context.
 */
class PropositionExtractionTemplateTest {

    private lateinit var renderer: JinjavaTemplateRenderer

    @BeforeEach
    fun setUp() {
        renderer = JinjavaTemplateRenderer(
            jinja = JinjaProperties(prefix = "classpath:/prompts/", suffix = ".jinja"),
            resourceLoader = DefaultResourceLoader()
        )
    }

    // Test domain classes
    @JsonClassDescription("A person in the system")
    data class Person(
        override val id: String,
        override val name: String,
        override val description: String,
        @field:Semantics([
            With(key = Proposition.PREDICATE, value = "works at")
        ])
        val employer: Company? = null,
    ) : NamedEntity

    @JsonClassDescription("A company or organization")
    data class Company(
        override val id: String,
        override val name: String,
        override val description: String,
    ) : NamedEntity

    private fun createTestContext(
        knownEntities: List<KnownEntity> = emptyList(),
        relations: Relations = Relations.empty(),
    ): SourceAnalysisContext {
        val schema = DataDictionary.fromClasses("test", Person::class.java, Company::class.java)
        return SourceAnalysisContext(
            schema = schema,
            entityResolver = AlwaysCreateEntityResolver,
            contextId = ContextId("test-context"),
            knownEntities = knownEntities,
            relations = relations,
        )
    }

    private fun createTemplateModel(
        context: SourceAnalysisContext,
        schemaAdherence: SchemaAdherence = SchemaAdherence.DEFAULT,
        existingPropositions: List<Proposition> = emptyList(),
        chunkText: String = "Test chunk text",
    ): TemplateModel {
        return TemplateModel(
            context = context,
            chunk = Chunk.create(
                text = chunkText,
                parentId = "source-1",
            ),
            schemaAdherence = schemaAdherence,
            existingPropositions = existingPropositions,
        )
    }

    @Nested
    inner class SchemaHintsTemplateTests {

        @Test
        fun `renders entity types from schema`() {
            val context = createTestContext()
            val model = createTemplateModel(context)

            val result = renderer.renderLoadedTemplate(
                "dice/schema_hints",
                mapOf("model" to model)
            )

            assertTrue(result.contains("Person"))
            assertTrue(result.contains("Company"))
        }

        @Test
        fun `renders relationship predicates from schema annotations`() {
            val context = createTestContext()
            val model = createTemplateModel(context)

            val result = renderer.renderLoadedTemplate(
                "dice/schema_hints",
                mapOf("model" to model)
            )

            assertTrue(result.contains("\"works at\""))
            assertTrue(result.contains("Company"))
        }

        @Test
        fun `relationship predicates section is not empty when schema has annotated relationships`() {
            val context = createTestContext()
            val model = createTemplateModel(context)

            val result = renderer.renderLoadedTemplate(
                "dice/schema_hints",
                mapOf("model" to model)
            )

            // Extract the relationship predicates section
            val predicatesSection = result.substringAfter("Relationship predicates (from schema): [")
                .substringBefore("]")
                .trim()

            // The section should contain the "works at" predicate from Person.employer
            assertFalse(predicatesSection.isEmpty(), "Relationship predicates section should not be empty. Full output:\n$result")
            assertTrue(predicatesSection.contains("Person"), "Should contain Person as the source type")
            assertTrue(predicatesSection.contains("works at"), "Should contain 'works at' predicate")
            assertTrue(predicatesSection.contains("Company"), "Should contain Company as the target type")
        }

        @Test
        fun `relationship predicates section format is correct`() {
            val context = createTestContext()
            val model = createTemplateModel(context)

            val result = renderer.renderLoadedTemplate(
                "dice/schema_hints",
                mapOf("model" to model)
            )

            // Should have format: Person "works at" Company
            assertTrue(
                result.contains(Regex("""Person\s+"works at"\s+Company""")),
                "Should contain properly formatted relationship predicate. Full output:\n$result"
            )
        }

        @Test
        fun `renders known entities with roles`() {
            val user = Person("user-1", "Alice", "A music enthusiast")
            val context = createTestContext(
                knownEntities = listOf(
                    KnownEntity.asCurrentUser(user),
                )
            )
            val model = createTemplateModel(context)

            val result = renderer.renderLoadedTemplate(
                "dice/schema_hints",
                mapOf("model" to model)
            )

            assertTrue(result.contains("Alice"))
            assertTrue(result.contains("user-1"))
            assertTrue(result.contains("The user in the conversation"))
        }

        @Test
        fun `renders additional relations`() {
            val context = createTestContext(
                relations = Relations.of(
                    Relation.proceduralForSubject("likes", "expresses positive preference for", "Person"),
                    Relation.proceduralForSubject("dislikes", "expresses negative preference for", "Person"),
                    Relation.semanticBetween("is expert in", "has deep knowledge of", "Person", "Topic"),
                )
            )
            val model = createTemplateModel(context)

            val result = renderer.renderLoadedTemplate(
                "dice/schema_hints",
                mapOf("model" to model)
            )

            assertTrue(result.contains("\"likes\""))
            assertTrue(result.contains("expresses positive preference for"))
            assertTrue(result.contains("\"dislikes\""))
            assertTrue(result.contains("subject: Person"))
            assertTrue(result.contains("\"is expert in\""))
            assertTrue(result.contains("object: Topic"))
        }

        @Test
        fun `does not render additional relations section when empty`() {
            val context = createTestContext(relations = Relations.empty())
            val model = createTemplateModel(context)

            val result = renderer.renderLoadedTemplate(
                "dice/schema_hints",
                mapOf("model" to model)
            )

            assertFalse(result.contains("Additional relation types:"))
        }

        @Test
        fun `renders strict entity adherence message`() {
            val context = createTestContext()
            val model = createTemplateModel(context, schemaAdherence = SchemaAdherence.STRICT)

            val result = renderer.renderLoadedTemplate(
                "dice/schema_hints",
                mapOf("model" to model)
            )

            assertTrue(result.contains("ENTITY MENTION RULES"))
            assertTrue(result.contains("ONLY create entity mentions for the schema types"))
        }

        @Test
        fun `renders relaxed entity adherence message`() {
            val context = createTestContext()
            val model = createTemplateModel(context, schemaAdherence = SchemaAdherence.RELAXED)

            val result = renderer.renderLoadedTemplate(
                "dice/schema_hints",
                mapOf("model" to model)
            )

            assertTrue(result.contains("Prefer propositions with the above entity types"))
            assertTrue(result.contains("feel free to extract IMPORTANT propositions"))
        }

        @Test
        fun `renders strict predicate adherence message`() {
            val context = createTestContext()
            val model = createTemplateModel(context, schemaAdherence = SchemaAdherence.STRICT)

            val result = renderer.renderLoadedTemplate(
                "dice/schema_hints",
                mapOf("model" to model)
            )

            assertTrue(result.contains("use the predicates defined in the schema"))
        }

        @Test
        fun `renders first-person pronoun guidance`() {
            val context = createTestContext()
            val model = createTemplateModel(context)

            val result = renderer.renderLoadedTemplate(
                "dice/schema_hints",
                mapOf("model" to model)
            )

            assertTrue(result.contains("First-person pronouns"))
            assertTrue(result.contains("refer to the user entity"))
        }
    }

    @Nested
    inner class ExistingPropositionsTemplateTests {

        @Test
        fun `renders existing propositions`() {
            val context = createTestContext()
            val existingProps = listOf(
                Proposition(
                    contextId = context.contextId,
                    text = "Alice works at Acme Corp",
                    mentions = emptyList(),
                    confidence = 0.9,
                ),
                Proposition(
                    contextId = context.contextId,
                    text = "Bob knows Alice",
                    mentions = emptyList(),
                    confidence = 0.8,
                ),
            )
            val model = createTemplateModel(context, existingPropositions = existingProps)

            val result = renderer.renderLoadedTemplate(
                "dice/existing_propositions",
                mapOf("model" to model)
            )

            assertTrue(result.contains("Alice works at Acme Corp"))
            assertTrue(result.contains("Bob knows Alice"))
            assertTrue(result.contains("DO NOT duplicate"))
        }

        @Test
        fun `renders no propositions message when empty`() {
            val context = createTestContext()
            val model = createTemplateModel(context, existingPropositions = emptyList())

            val result = renderer.renderLoadedTemplate(
                "dice/existing_propositions",
                mapOf("model" to model)
            )

            assertTrue(result.contains("NO propositions have been extracted yet"))
        }
    }

    @Nested
    inner class CanonicalFormTemplateTests {

        @Test
        fun `renders canonical form include`() {
            val result = renderer.renderLoadedTemplate("dice/canonical_form", emptyMap())

            assertTrue(result.contains("Canonical Form"))
            assertTrue(result.contains("simple present tense"))
            assertTrue(result.contains("most direct verb"))
            assertTrue(result.contains("Avoid filler words"))
        }
    }

    @Nested
    inner class ClassifyPropositionTemplateTests {

        @Test
        fun `renders classify proposition prompt`() {
            val result = renderer.renderLoadedTemplate(
                "dice/classify_proposition",
                mapOf(
                    "newProposition" to mapOf(
                        "text" to "Alice likes Bach",
                        "confidence" to 0.9,
                        "reasoning" to "Stated explicitly",
                    ),
                    "candidates" to listOf(
                        mapOf("id" to "p1", "text" to "Alice enjoys classical music", "confidence" to 0.8),
                        mapOf("id" to "p2", "text" to "Alice works at Acme", "confidence" to 0.7),
                    ),
                )
            )

            assertTrue(result.contains("Alice likes Bach"))
            assertTrue(result.contains("Alice enjoys classical music"))
            assertTrue(result.contains("IDENTICAL"))
            assertTrue(result.contains("UNRELATED"))
        }
    }

    @Nested
    inner class ExtractPropositionsTemplateTests {

        @Test
        fun `renders complete extraction prompt`() {
            val user = Person("user-1", "Rod", "A classical music fan")
            val context = createTestContext(
                knownEntities = listOf(KnownEntity.asCurrentUser(user)),
                relations = Relations.of(
                    Relation.proceduralForSubject("likes", "expresses positive preference for", "Person"),
                )
            )
            val model = createTemplateModel(context, chunkText = "Rod said he likes Reger")

            val result = renderer.renderLoadedTemplate(
                "dice/extract_propositions",
                mapOf("model" to model)
            )

            // Verify includes schema hints
            assertTrue(result.contains("Person"))
            assertTrue(result.contains("Company"))

            // Verify includes known entities
            assertTrue(result.contains("Rod"))

            // Verify includes additional relations
            assertTrue(result.contains("\"likes\""))

            // Verify includes guidelines
            assertTrue(result.contains("Single fact per proposition"))
            assertTrue(result.contains("SUBJECT"))
            assertTrue(result.contains("OBJECT"))

            // Verify includes canonical form
            assertTrue(result.contains("Canonical Form"), "Should include canonical_form.jinja")
            assertTrue(result.contains("simple present tense"))

            // Verify includes chunk text
            assertTrue(result.contains("Rod said he likes Reger"))
        }

        @Test
        fun `renders SNR instruction`() {
            val context = createTestContext()
            val model = createTemplateModel(context)

            val result = renderer.renderLoadedTemplate(
                "dice/extract_propositions",
                mapOf("model" to model)
            )

            assertTrue(result.contains("signal-to-noise ratio"))
        }

        @Test
        fun `renders confidence qualification guidance`() {
            val context = createTestContext()
            val model = createTemplateModel(context)

            val result = renderer.renderLoadedTemplate(
                "dice/extract_propositions",
                mapOf("model" to model)
            )

            assertTrue(result.contains("hedging language"))
            assertTrue(result.contains("Explicit factual statement"))
        }

        @Test
        fun `renders default ALL perspective`() {
            val context = createTestContext()
            val model = createTemplateModel(context)

            val result = renderer.renderLoadedTemplate(
                "dice/extract_propositions",
                mapOf("model" to model)
            )

            assertTrue(result.contains("Speaker attribution"))
            assertTrue(result.contains(ExtractionPerspective.ALL.description))
        }

        @Test
        fun `renders USER perspective`() {
            val context = createTestContext()
            val model = createTemplateModel(context).copy(
                perspective = ExtractionPerspective.USER,
            )

            val result = renderer.renderLoadedTemplate(
                "dice/extract_propositions",
                mapOf("model" to model)
            )

            assertTrue(result.contains("SOLELY from the user"))
        }

        @Test
        fun `renders AGENT perspective`() {
            val context = createTestContext()
            val model = createTemplateModel(context).copy(
                perspective = ExtractionPerspective.AGENT,
            )

            val result = renderer.renderLoadedTemplate(
                "dice/extract_propositions",
                mapOf("model" to model)
            )

            assertTrue(result.contains("assistant's own knowledge"))
        }

        @Test
        fun `renders NON_USER_RELATIONSHIPS perspective when opted in`() {
            val context = createTestContext()
            val model = createTemplateModel(context).copy(
                perspective = ExtractionPerspective.NON_USER_RELATIONSHIPS,
            )

            val result = renderer.renderLoadedTemplate(
                "dice/extract_propositions",
                mapOf("model" to model)
            )

            assertTrue(
                result.contains("even when the workspace user is not a"),
                "NON_USER_RELATIONSHIPS additive clause should reach the extraction prompt",
            )
            // The clause must defer to the schema's relationship types, not hardcode a
            // fixed list (employment/role/affiliation). This is what lets a new case like
            // "X is Y's dentist" work by adding a schema relation, with no enum edit.
            assertTrue(
                result.contains("relationship types defined in the schema"),
                "NON_USER_RELATIONSHIPS should point at the schema's relations, not a hardcoded list",
            )
            assertFalse(
                result.contains("employment, role, or affiliation"),
                "NON_USER_RELATIONSHIPS must not hardcode the old fixed relationship list",
            )
        }

        @Test
        fun `default extraction prompt is inert — no non-user-relationship clause`() {
            // Proves the new perspective is opt-in: the default (ALL) prompt must NOT
            // carry the non-user-relationship directive, so existing consumers are unchanged.
            val context = createTestContext()
            val model = createTemplateModel(context)

            val result = renderer.renderLoadedTemplate(
                "dice/extract_propositions",
                mapOf("model" to model)
            )

            assertFalse(
                result.contains("even when the workspace user is not a"),
                "Default prompt must not mine non-user relationships",
            )
        }

        @Test
        fun `shows earlier window text as context apart from the text to extract from`() {
            val model = TemplateModel(
                context = createTestContext(),
                chunk = Chunk.create(
                    text = "Bob: Good for you.",
                    parentId = "source-1",
                    metadata = mapOf(
                        "source_type" to "incremental",
                        AbstractIncrementalAnalyzer.PRECEDING_TEXT_KEY to "Alice: I work at Acme.",
                    ),
                ),
                schemaAdherence = SchemaAdherence.DEFAULT,
                existingPropositions = emptyList(),
            )

            val result = renderer.renderLoadedTemplate("dice/extract_propositions", mapOf("model" to model))

            val earlier = result.substringAfter("<earlier_text>").substringBefore("</earlier_text>")
            val text = result.substringAfter("<text>").substringBefore("</text>")
            assertTrue(earlier.contains("Alice: I work at Acme."), result)
            assertTrue(text.contains("Bob: Good for you."), result)
            assertFalse(text.contains("Acme"), result)
            assertTrue(result.contains("Do NOT extract propositions that are stated only in the earlier text."))
        }

        @Test
        fun `says a request to remember something in the earlier text is not extracted again`() {
            val model = TemplateModel(
                context = createTestContext(),
                chunk = Chunk.create(
                    text = "Alice: Thanks.",
                    parentId = "source-1",
                    metadata = mapOf(
                        "source_type" to "incremental",
                        AbstractIncrementalAnalyzer.PRECEDING_TEXT_KEY to "Alice: Remember this: I work at Acme.",
                    ),
                ),
                schemaAdherence = SchemaAdherence.DEFAULT,
                existingPropositions = emptyList(),
            )

            val result = renderer.renderLoadedTemplate("dice/extract_propositions", mapOf("model" to model))

            // The general guidance says to always extract a request to remember something, so the
            // earlier-text block has to say that this does not reach back into the earlier text.
            val earlierBlock = result.substringBefore("<earlier_text>").substringAfter("Speaker attribution")
            assertTrue(
                earlierBlock.contains("This includes a request to remember something"),
                result,
            )
            assertTrue(
                earlierBlock.contains("was already handled when that text was analysed, so do not extract it again"),
                result,
            )
        }

        @Test
        fun `leaves out preceding_text on a chunk that did not come from incremental analysis`() {
            // Other callers may already use a preceding_text metadata entry for their own purposes,
            // so the prompt only shows it for chunks the incremental analyzer marked as its own.
            val model = TemplateModel(
                context = createTestContext(),
                chunk = Chunk.create(
                    text = "The office opens at nine.",
                    parentId = "doc-1",
                    metadata = mapOf(AbstractIncrementalAnalyzer.PRECEDING_TEXT_KEY to "Internal review notes"),
                ),
                schemaAdherence = SchemaAdherence.DEFAULT,
                existingPropositions = emptyList(),
            )

            val result = renderer.renderLoadedTemplate("dice/extract_propositions", mapOf("model" to model))

            assertFalse(result.contains("<earlier_text>"), result)
            assertFalse(result.contains("Internal review notes"), result)
            assertTrue(result.contains("The office opens at nine."), result)
        }

        private fun renderWithSourceType(sourceType: Any?): String {
            val metadata = mutableMapOf<String, Any>(
                AbstractIncrementalAnalyzer.PRECEDING_TEXT_KEY to "Internal review notes",
            )
            if (sourceType != null) metadata["source_type"] = sourceType
            val model = TemplateModel(
                context = createTestContext(),
                chunk = Chunk.create(text = "The office opens at nine.", parentId = "doc-1", metadata = metadata),
                schemaAdherence = SchemaAdherence.DEFAULT,
                existingPropositions = emptyList(),
            )
            return renderer.renderLoadedTemplate("dice/extract_propositions", mapOf("model" to model))
        }

        @Test
        fun `renders a chunk whose source_type is a number, without an earlier text block`() {
            val result = renderWithSourceType(7)

            assertFalse(result.contains("<earlier_text>"), result)
            assertTrue(result.contains("The office opens at nine."), result)
        }

        @Test
        fun `leaves out the earlier text block when source_type is true`() {
            val result = renderWithSourceType(true)

            assertFalse(result.contains("<earlier_text>"), result)
            assertFalse(result.contains("Internal review notes"), result)
        }

        @Test
        fun `still shows the earlier text block when source_type is incremental`() {
            val result = renderWithSourceType("incremental")

            assertTrue(result.contains("<earlier_text>"), result)
            assertTrue(result.contains("Internal review notes"), result)
        }

        @Test
        fun `leaves out the earlier text block when a chunk has none`() {
            val result = renderer.renderLoadedTemplate(
                "dice/extract_propositions",
                mapOf("model" to createTemplateModel(createTestContext())),
            )

            assertFalse(result.contains("<earlier_text>"), result)
        }
    }

    @Nested
    inner class PerspectiveThreadingTests {

        @Test
        fun `context perspective defaults to null and overrides on demand`() {
            val context = createTestContext()
            // Default: no per-call perspective — the extractor's own perspective stays in force.
            org.junit.jupiter.api.Assertions.assertNull(context.perspective)

            val withPerspective = context.withPerspective(ExtractionPerspective.NON_USER_RELATIONSHIPS)
            org.junit.jupiter.api.Assertions.assertEquals(
                ExtractionPerspective.NON_USER_RELATIONSHIPS,
                withPerspective.perspective,
            )
            // Original is untouched (immutability) and unrelated copies preserve the perspective.
            org.junit.jupiter.api.Assertions.assertNull(context.perspective)
            org.junit.jupiter.api.Assertions.assertEquals(
                ExtractionPerspective.NON_USER_RELATIONSHIPS,
                withPerspective.withPromptVariables(mapOf("k" to "v")).perspective,
            )
        }
    }
}
