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

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.core.TreeNode
import tools.jackson.core.JsonGenerator
import tools.jackson.core.StreamReadConstraints
import tools.jackson.core.StreamWriteConstraints
import tools.jackson.core.json.JsonFactory
import tools.jackson.core.json.JsonWriteFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.MapperFeature
import tools.jackson.databind.SerializationContext
import tools.jackson.databind.SerializationFeature
import tools.jackson.databind.cfg.DateTimeFeature
import tools.jackson.databind.cfg.EnumFeature
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.module.SimpleModule
import tools.jackson.databind.ser.std.StdSerializer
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
 * Builds the same mapper as [diceJsonMapper] for the file store. It reads and writes JSON nested up
 * to 1000 levels deep, as Jackson 2 did, so older files still open and save, and it writes Jackson 2
 * tree values a caller put in proposition metadata as their JSON.
 *
 * @return a new mapper with the Kotlin module registered and a nesting limit of 1000
 */
internal fun diceFileJsonMapper(): JsonMapper = JsonMapper.builder(
    JsonFactory.builder()
        .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(1000).build())
        .streamWriteConstraints(StreamWriteConstraints.builder().maxNestingDepth(1000).build())
        .build()
)
    .withDiceSettings()
    .addModule(SimpleModule("DiceLegacyTreeNodes").addSerializer(TreeNode::class.java, LegacyTreeNodeSerializer))
    .build()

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
 * Writes Jackson 2 tree values a caller put in stored metadata, copying them token by token so
 * numbers keep their exact type and precision. It goes away when DICE drops Jackson 2 in 1.0.
 */
private object LegacyTreeNodeSerializer : StdSerializer<TreeNode>(TreeNode::class.java) {

    override fun serialize(value: TreeNode, gen: JsonGenerator, ctxt: SerializationContext) {
        value.traverse().use { parser ->
            while (true) {
                val token = parser.nextToken() ?: break
                copyToken(token, parser, gen, ctxt)
            }
        }
    }

    private fun copyToken(token: JsonToken, p: JsonParser, gen: JsonGenerator, ctxt: SerializationContext) {
        when (token) {
            JsonToken.START_OBJECT -> gen.writeStartObject()
            JsonToken.END_OBJECT -> gen.writeEndObject()
            JsonToken.START_ARRAY -> gen.writeStartArray()
            JsonToken.END_ARRAY -> gen.writeEndArray()
            JsonToken.FIELD_NAME -> gen.writeName(p.currentName())
            JsonToken.VALUE_STRING -> gen.writeString(p.text)
            JsonToken.VALUE_NUMBER_INT -> when (p.numberType) {
                JsonParser.NumberType.BIG_INTEGER -> gen.writeNumber(p.bigIntegerValue)
                else -> gen.writeNumber(p.longValue)
            }
            JsonToken.VALUE_NUMBER_FLOAT -> when (p.numberType) {
                JsonParser.NumberType.BIG_DECIMAL -> gen.writeNumber(p.decimalValue)
                JsonParser.NumberType.FLOAT -> gen.writeNumber(p.floatValue)
                else -> gen.writeNumber(p.doubleValue)
            }
            JsonToken.VALUE_TRUE -> gen.writeBoolean(true)
            JsonToken.VALUE_FALSE -> gen.writeBoolean(false)
            // Jackson 2's tree parser reports a missing node as NOT_AVAILABLE, and Jackson 2 writes it as null.
            JsonToken.VALUE_NULL, JsonToken.NOT_AVAILABLE -> gen.writeNull()
            JsonToken.VALUE_EMBEDDED_OBJECT -> when (val embedded = p.embeddedObject) {
                null -> gen.writeNull()
                is ByteArray -> gen.writeBinary(embedded)
                else -> ctxt.writeValue(gen, embedded)
            }
        }
    }
}
