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
package com.embabel.dice.proposition.revision

import com.embabel.agent.core.ContextId
import com.embabel.dice.proposition.EntityMention
import com.embabel.dice.proposition.MentionRole
import com.embabel.dice.proposition.Proposition
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FoldGuardTest {

    private fun p(text: String, vararg mentions: EntityMention) =
        Proposition(contextId = ContextId("guard"), text = text, mentions = mentions.toList(), confidence = 0.8)

    @Test
    fun `numbers agree however they are written`() {
        assertEquals(FoldGuard.quantities("The drive holds 3TB"), FoldGuard.quantities("The drive holds 3 TB"))
        assertEquals(FoldGuard.quantities("The quote is $1,200.00"), FoldGuard.quantities("The quote is $1200"))
        assertEquals(FoldGuard.quantities("Alex has two cats"), FoldGuard.quantities("Alex has 2 cats"))
        assertEquals(FoldGuard.quantities("It shipped on the 3rd"), FoldGuard.quantities("It shipped on the 3"))
    }

    @Test
    fun `different numbers, units, months and days differ`() {
        assertNotEquals(FoldGuard.quantities("The fee is 2.5 dollars"), FoldGuard.quantities("The fee is 25 dollars"))
        assertNotEquals(FoldGuard.quantities("It takes 3 days"), FoldGuard.quantities("It takes 3 weeks"))
        assertNotEquals(FoldGuard.quantities("Due on 9 March"), FoldGuard.quantities("Due on 9 April"))
        assertNotEquals(FoldGuard.quantities("Due on May 9"), FoldGuard.quantities("Due on 9"))
        assertNotEquals(FoldGuard.quantities("The call is today"), FoldGuard.quantities("The call is tomorrow"))
        assertNotEquals(FoldGuard.quantities("The call is on Monday"), FoldGuard.quantities("The call is on Tuesday"))
        assertNotEquals(FoldGuard.quantities("It is -5 degrees"), FoldGuard.quantities("It is 5 degrees"))
        assertEquals(FoldGuard.quantities("It is -5 degrees"), FoldGuard.quantities("It is \u22125 degrees"))
        assertEquals(FoldGuard.quantities("Pages 3-5 cover COVID-19"), listOf("19", "3", "5"))
    }

    @Test
    fun `may and march count as months only next to a number`() {
        assertEquals(emptyList<String>(), FoldGuard.quantities("Alex may march in the parade"))
        assertEquals(listOf("3", "month:3"), FoldGuard.quantities("Due on 3 March"))
    }

    @Test
    fun `entities are compared by resolved id, else by span, roles aside`() {
        val alexSubject = EntityMention("Alex", "Person", "alex-1", MentionRole.SUBJECT)
        val alexObject = EntityMention("alex", "Person", "alex-1", MentionRole.OBJECT)
        val otherAlex = EntityMention("Alex", "Person", "alex-2")
        val unresolved = EntityMention("ALEX", "Person")
        assertTrue(FoldGuard.sameMentions(listOf(alexSubject), listOf(alexObject)))
        assertFalse(FoldGuard.sameMentions(listOf(alexSubject), listOf(otherAlex)))
        assertTrue(FoldGuard.sameMentions(listOf(alexSubject), listOf(unresolved)))
        assertTrue(FoldGuard.sameMentions(listOf(alexSubject), emptyList()))
        assertFalse(FoldGuard.sameMentions(listOf(alexSubject), listOf(alexObject, EntityMention("Sam", "Person", "sam-1"))))
    }

    @Test
    fun `negation on one side only blocks a fold`() {
        assertEquals("opposite polarity", FoldGuard.reasonAgainst(p("Sam approved the budget"), p("Sam did not approve the budget")))
        assertNull(FoldGuard.reasonAgainst(p("Sam did not approve the budget"), p("Sam never approved the budget")))
    }

    @Test
    fun `a negation written with a typographic apostrophe counts`() {
        assertEquals("opposite polarity", FoldGuard.reasonAgainst(p("Sam approved the budget"), p("Sam didn’t approve the budget")))
        assertNull(FoldGuard.reasonAgainst(p("Sam didn't approve the budget"), p("Sam didn’t approve the budget")))
    }

    @Test
    fun `tens written as words count as numbers`() {
        assertNotEquals(FoldGuard.quantities("Alex has twenty cats"), FoldGuard.quantities("Alex has thirty cats"))
        assertEquals(FoldGuard.quantities("Alex has twenty cats"), FoldGuard.quantities("Alex has 20 cats"))
    }

    @Test
    fun `a minus sign before the currency symbol counts`() {
        assertNotEquals(FoldGuard.quantities("The balance is -$5"), FoldGuard.quantities("The balance is $5"))
        assertEquals(FoldGuard.quantities("The balance is -$5"), FoldGuard.quantities("The balance is $-5"))
        assertEquals(listOf("3", "5"), FoldGuard.quantities("Pages 3 - 5"))
    }

    @Test
    fun `every contracted negation counts`() {
        for (negated in listOf("hasn't", "haven't", "hadn't", "weren't", "couldn't", "wouldn't", "shouldn't")) {
            assertEquals("opposite polarity", FoldGuard.reasonAgainst(p("Sam paid the invoice"), p("Sam $negated paid the invoice")), negated)
        }
    }

    @Test
    fun `a real restatement passes`() {
        assertNull(FoldGuard.reasonAgainst(p("Alex sent the contract"), p("The contract was sent by Alex")))
    }
}
