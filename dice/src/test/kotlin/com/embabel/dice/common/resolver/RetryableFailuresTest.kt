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
package com.embabel.dice.common.resolver

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.net.SocketTimeoutException

/*
 * Contract for isRetryableFailure, the cause-chain walk behind withRetryableFailure (embabel/dice#275).
 *
 * C1  A null test picks out nothing.
 * C2  The test is asked about the exception and each cause, however deep.
 * C3  A cycle in the cause chain ends the walk instead of looping.
 * C4  Causes are compared by identity, so an exception class whose equals makes every
 *     instance equal does not stop the walk at its first cause.
 */
class RetryableFailuresTest {

    private val isTimeout: (Throwable) -> Boolean = { it is SocketTimeoutException }

    @Test
    fun `C1 a null test picks out nothing`() {
        assertFalse(isRetryableFailure(null, SocketTimeoutException("slow")))
    }

    @Test
    fun `C2 a cause deep in the chain is found`() {
        val failure = RuntimeException("outer", IllegalStateException("middle", SocketTimeoutException("slow")))
        assertTrue(isRetryableFailure(isTimeout, failure))
        assertFalse(isRetryableFailure(isTimeout, RuntimeException("outer", IllegalStateException("middle"))))
    }

    @Test
    fun `C3 a cycle in the cause chain ends the walk`() {
        val first = RuntimeException("first")
        val second = RuntimeException("second")
        first.initCause(second)
        second.initCause(first)
        assertFalse(isRetryableFailure(isTimeout, first))
    }

    @Test
    fun `C4 causes are tracked by identity, not equals`() {
        val failure = AllEqualException("outer", AllEqualException("middle", SocketTimeoutException("slow")))
        assertTrue(isRetryableFailure(isTimeout, failure))
    }

    private class AllEqualException(message: String, cause: Throwable) : RuntimeException(message, cause) {
        override fun equals(other: Any?): Boolean = other is AllEqualException
        override fun hashCode(): Int = 1
    }
}
