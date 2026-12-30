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

import com.embabel.dice.proposition.PropositionStanding
import com.embabel.dice.proposition.StandingStage
import com.embabel.dice.proposition.StandingVocabulary
import com.embabel.dice.proposition.extraction.assembly.CompactFormat
import com.embabel.dice.proposition.extraction.assembly.ExtractionAssembly
import com.embabel.dice.proposition.revision.StandingChangeResolver
import com.embabel.dice.proposition.revision.StandingResolution
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner

/** Wiring tests for [StandingResolutionAutoConfiguration]. */
class StandingResolutionAutoConfigurationTest {

    private val runner = ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(StandingResolutionAutoConfiguration::class.java))

    @Test
    fun `no properties leave standing changes open`() {
        runner.run { ctx ->
            assertThat(ctx.getBean(StandingChangeResolver::class.java)).isSameAs(StandingChangeResolver.DEFAULT)
        }
    }

    @Test
    fun `newest picks the newest-by-date resolver`() {
        runner.withPropertyValues("embabel.dice.revision.standing-changes=newest").run { ctx ->
            assertThat(ctx.getBean(StandingChangeResolver::class.java)).isSameAs(StandingChangeResolver.NEWEST)
        }
    }

    @Test
    fun `an application's own resolver wins`() {
        val own = StandingChangeResolver { _, _ -> StandingResolution.open("own") }
        runner.withPropertyValues("embabel.dice.revision.standing-changes=newest")
            .withBean(StandingChangeResolver::class.java, { own })
            .run { ctx -> assertThat(ctx.getBean(StandingChangeResolver::class.java)).isSameAs(own) }
    }

    @Test
    fun `no standing words declared give mail's`() {
        runner.run { ctx -> assertThat(ctx.getBean(StandingVocabulary::class.java)).isSameAs(StandingVocabulary.DEFAULT) }
    }

    @Test
    fun `standing words are declared by property, each with its stage, in the order given`() {
        runner.withPropertyValues(
            "embabel.dice.standings.words.suspected=open",
            "embabel.dice.standings.words.confirmed=settled",
            "embabel.dice.standings.words[ruled out]=rejected",
            "embabel.dice.standings.descriptions.suspected=the doctor suspects it, not yet confirmed",
        ).run { ctx ->
            val vocabulary = ctx.getBean(StandingVocabulary::class.java)
            assertThat(vocabulary.standings.map { it.name }).containsExactly("SUSPECTED", "CONFIRMED", "RULED_OUT")
            assertThat(vocabulary.of("ruled out")?.stage).isEqualTo(StandingStage.REJECTED)
            assertThat(vocabulary.of("suspected")?.description).isEqualTo("the doctor suspects it, not yet confirmed")
        }
    }

    @Test
    fun `a description for a word not declared stops startup`() {
        runner.withPropertyValues(
            "embabel.dice.standings.words.suspected=open",
            "embabel.dice.standings.descriptions.confirmed=settled by a test",
        ).run { ctx -> assertThat(ctx).hasFailed() }
    }

    @Test
    fun `an unknown stage, or one word declared twice, stops startup`() {
        runner.withPropertyValues("embabel.dice.standings.words.suspected=maybe")
            .run { ctx -> assertThat(ctx).hasFailed() }
        runner.withPropertyValues(
            "embabel.dice.standings.words[ruled out]=rejected",
            "embabel.dice.standings.words[ruled-out]=withdrawn",
        ).run { ctx ->
            assertThat(ctx).hasFailed()
            assertThat(ctx.startupFailure).rootCause().hasMessageContaining("names each word once")
        }
    }

    @Test
    fun `an application's own vocabulary wins`() {
        val own = StandingVocabulary.of(PropositionStanding("draft", StandingStage.OPEN))
        runner.withPropertyValues("embabel.dice.standings.words.suspected=open")
            .withBean(StandingVocabulary::class.java, { own })
            .run { ctx -> assertThat(ctx.getBean(StandingVocabulary::class.java)).isSameAs(own) }
    }

    @Test
    fun `the small-model format asks for the declared words`() {
        runner.withConfiguration(AutoConfigurations.of(PropositionExtractionAutoConfiguration::class.java))
            .withPropertyValues(
                "embabel.dice.extraction.assembly=small-model",
                "embabel.dice.standings.words.suspected=open",
            ).run { ctx ->
                val format = ctx.getBean(ExtractionAssembly::class.java).format as CompactFormat
                assertThat(format.standings.standings.map { it.name }).containsExactly("SUSPECTED")
            }
    }
}
