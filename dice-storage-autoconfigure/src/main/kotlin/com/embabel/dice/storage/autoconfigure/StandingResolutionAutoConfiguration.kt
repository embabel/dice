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
import org.jetbrains.annotations.ApiStatus
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean

/**
 * How revision treats a standing change, the same claim said to stand differently.
 *
 * `embabel.dice.revision.standing-changes` picks a well-known [StandingChangeResolver]: `open` (the
 * default, [StandingChangeResolver.DEFAULT]: both kept, the conflict left open) or `newest`
 * ([StandingChangeResolver.NEWEST]: the newer statement holds, as a conversation moves on).
 */
@ApiStatus.Experimental
@ConfigurationProperties(prefix = DicePropertyPrefixes.REVISION)
data class RevisionProperties(
    /** The well-known resolver to build. */
    val standingChanges: StandingChanges = StandingChanges.OPEN,
) {

    /** The well-known standing-change resolvers. */
    enum class StandingChanges {
        /** [StandingChangeResolver.DEFAULT]. */
        OPEN,

        /** [StandingChangeResolver.NEWEST]. */
        NEWEST,
    }
}

/**
 * Builds the [StandingChangeResolver] bean `embabel.dice.revision.standing-changes` picks, unless the
 * application declares its own (a classifier with an agreement loop, Prolog rules, an authority
 * guard). Dice does not build the reviser; an application hands this bean to
 * `LlmPropositionReviser.withStandingResolver`.
 */
@ApiStatus.Experimental
@AutoConfiguration
@EnableConfigurationProperties(RevisionProperties::class)
class StandingResolutionAutoConfiguration(
    private val props: RevisionProperties,
) {

    private val logger = LoggerFactory.getLogger(StandingResolutionAutoConfiguration::class.java)

    @Bean
    @ConditionalOnMissingBean(StandingChangeResolver::class)
    fun standingChangeResolver(): StandingChangeResolver {
        logger.info("Standing changes: {}", props.standingChanges)
        return when (props.standingChanges) {
            RevisionProperties.StandingChanges.OPEN -> StandingChangeResolver.DEFAULT
            RevisionProperties.StandingChanges.NEWEST -> StandingChangeResolver.NEWEST
        }
    }
}
