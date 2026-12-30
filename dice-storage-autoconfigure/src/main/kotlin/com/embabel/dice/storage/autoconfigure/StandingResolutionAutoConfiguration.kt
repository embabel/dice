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
 * The standing words an application's propositions may stand in, each on a [StandingStage].
 *
 * `embabel.dice.standings.words.<word>=<stage>` declares them in order, a stage being `open`,
 * `settled`, `rejected` or `withdrawn`; a word with spaces goes in brackets
 * (`embabel.dice.standings.words[ruled out]=rejected`). `embabel.dice.standings.descriptions.<word>`
 * says what a word means, for the small-model prompt. With no words declared, the vocabulary is mail's
 * ([StandingVocabulary.DEFAULT]).
 */
@ApiStatus.Experimental
@ConfigurationProperties(prefix = DicePropertyPrefixes.STANDINGS)
data class StandingsProperties(
    /** Each word and its stage, in the order a prompt lists them. */
    val words: Map<String, StandingStage> = emptyMap(),
    /** What a declared word means, by word. */
    val descriptions: Map<String, String> = emptyMap(),
) {

    /** The vocabulary these properties declare: mail's when they declare no words. */
    fun vocabulary(): StandingVocabulary {
        if (words.isEmpty()) {
            require(descriptions.isEmpty()) {
                "${DicePropertyPrefixes.STANDINGS}.descriptions needs ${DicePropertyPrefixes.STANDINGS}.words: describe declared words only"
            }
            return StandingVocabulary.DEFAULT
        }
        val vocabulary = StandingVocabulary.of(words.map { (word, stage) -> PropositionStanding(word, stage) })
        val described = descriptions.mapKeys { (word, _) ->
            requireNotNull(vocabulary.of(word)) {
                "${DicePropertyPrefixes.STANDINGS}.descriptions names '$word', which is not one of ${DicePropertyPrefixes.STANDINGS}.words"
            }.name
        }
        return StandingVocabulary.of(vocabulary.standings.map { PropositionStanding(it.name, it.stage, described[it.name]) })
    }
}

/**
 * Builds the [StandingVocabulary] bean `embabel.dice.standings.*` declares (mail's words when none are
 * declared), and the [StandingChangeResolver] bean `embabel.dice.revision.standing-changes` picks,
 * each unless the application declares its own (for the resolver: a classifier with an agreement
 * loop, Prolog rules, an authority guard). The small-model extraction format, the graph store and
 * the REST controller take the vocabulary bean. Dice does not build the reviser; an application hands
 * the resolver bean to `LlmPropositionReviser.withStandingResolver`.
 */
@ApiStatus.Experimental
@AutoConfiguration
@EnableConfigurationProperties(RevisionProperties::class, StandingsProperties::class)
class StandingResolutionAutoConfiguration(
    private val props: RevisionProperties,
    private val standingsProps: StandingsProperties,
) {

    private val logger = LoggerFactory.getLogger(StandingResolutionAutoConfiguration::class.java)

    @Bean
    @ConditionalOnMissingBean(StandingVocabulary::class)
    fun standingVocabulary(): StandingVocabulary =
        standingsProps.vocabulary().also { logger.info("Standing words: {}", it) }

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
