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
}
