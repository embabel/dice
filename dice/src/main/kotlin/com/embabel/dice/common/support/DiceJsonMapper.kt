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

import tools.jackson.core.json.JsonWriteFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.MapperFeature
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
 * escaped surrogate pairs.
 *
 * @return a new mapper with the Kotlin module registered
 */
internal fun diceJsonMapper(): JsonMapper = JsonMapper.builder()
    .addModule(KotlinModule.Builder().disable(KotlinFeature.StrictNullChecks).build())
    .enable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS)
    .enable(DateTimeFeature.WRITE_DURATIONS_AS_TIMESTAMPS)
    .disable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
    .disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
    .disable(JsonWriteFeature.COMBINE_UNICODE_SURROGATES_IN_UTF8)
    .disable(EnumFeature.WRITE_ENUMS_USING_TO_STRING)
    .disable(EnumFeature.READ_ENUMS_USING_TO_STRING)
    .build()
