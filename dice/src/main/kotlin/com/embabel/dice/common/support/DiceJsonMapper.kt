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
package com.embabel.dice.common.support

import com.embabel.dice.temporal.TemporalMetadata
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import tools.jackson.core.StreamReadConstraints
import tools.jackson.core.json.JsonFactory
import tools.jackson.core.json.JsonWriteFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.MapperFeature
import tools.jackson.databind.SerializationFeature
import tools.jackson.databind.cfg.DateTimeFeature
import tools.jackson.databind.cfg.EnumFeature
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinFeature
import tools.jackson.module.kotlin.KotlinModule

/**
 * Builds a Jackson 3 mapper that writes and reads JSON the way DICE did on Jackson 2.
 *
 * Stored files and tool output keep the same layout after the switch. Dates and durations are
 * written as numeric timestamps, properties keep declaration order, enums use their names, a null
 * for a primitive reads as its default, and characters outside the basic plane are written as
 * escaped surrogate pairs. A value with nothing at all to write fails, as it did on Jackson 2,
 * instead of quietly becoming `{}`.
 *
 * This mapper keeps Jackson 3's default read nesting limit of 500.
 *
 * @return a new mapper with the Kotlin module registered
 */
internal fun diceJsonMapper(): JsonMapper = JsonMapper.builder()
    .withDiceSettings()
    .build()

/**
 * Builds the mapper the JSON file store reads its file with. It has the same settings as
 * [diceJsonMapper] and reads JSON nested up to 1000 levels deep, as Jackson 2 did, so older files
 * still open. Every other read limit is the process default, so a limit the host sets still applies.
 * Like the Jackson 2 store, it refuses a file whose nested records carry a field it does
 * not know. It skips the derived `isCurrent` flag stored with temporal metadata.
 *
 * An integer timestamp reads as epoch milliseconds, which is how Jackson 2 wrote dates with
 * nanosecond timestamps turned off. A decimal timestamp reads as seconds with nanoseconds.
 *
 * @return a new mapper with the Kotlin module registered and a read nesting limit of 1000
 */
internal fun diceFileJsonMapper(): JsonMapper = JsonMapper.builder(
    JsonFactory.builder()
        .streamReadConstraints(StreamReadConstraints.defaults().rebuild().maxNestingDepth(FILE_NESTING_DEPTH).build())
        .build()
)
    .withDiceSettings()
    .disable(DateTimeFeature.READ_DATE_TIMESTAMPS_AS_NANOSECONDS)
    .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
    .addMixIn(TemporalMetadata::class.java, TemporalMetadataFileMixin::class.java)
    .build()

private const val FILE_NESTING_DEPTH = 1000

/**
 * Applies the settings both DICE mappers share, so the two can't drift apart.
 */
private fun JsonMapper.Builder.withDiceSettings(): JsonMapper.Builder = this
    .addModule(KotlinModule.Builder().disable(KotlinFeature.StrictNullChecks).build())
    .enable(SerializationFeature.FAIL_ON_EMPTY_BEANS)
    .enable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS)
    .enable(DateTimeFeature.WRITE_DURATIONS_AS_TIMESTAMPS)
    .disable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
    .disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
    .disable(JsonWriteFeature.COMBINE_UNICODE_SURROGATES_IN_UTF8)
    .disable(EnumFeature.WRITE_ENUMS_USING_TO_STRING)
    .disable(EnumFeature.READ_ENUMS_USING_TO_STRING)

/**
 * Keeps writing the derived `isCurrent` flag, as Jackson 2 did, and skips it on read so strict
 * reading still opens those files.
 */
@JsonIgnoreProperties(value = ["isCurrent"], allowGetters = true)
private abstract class TemporalMetadataFileMixin
