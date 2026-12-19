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

import java.util.Collections
import java.util.IdentityHashMap

/**
 * True when [isRetryable] picks out [failure] or any exception in its cause chain.
 *
 * Entity resolution uses this to tell a failure that means "try again later" (a timeout, a busy
 * model server) from one it may treat as "nothing found". LLM and embedding clients often wrap the
 * underlying exception, so each cause is checked too. Causes are tracked by identity, so a cycle in
 * the chain is not followed twice and an exception class that overrides `equals` cannot cut the walk short.
 *
 * @param isRetryable The application's test; null means no failure is retryable
 * @param failure The exception that was caught
 */
internal fun isRetryableFailure(isRetryable: ((Throwable) -> Boolean)?, failure: Throwable): Boolean {
    if (isRetryable == null) return false
    val seen: MutableSet<Throwable> = Collections.newSetFromMap(IdentityHashMap())
    var current: Throwable? = failure
    while (current != null && seen.add(current)) {
        if (isRetryable(current)) return true
        current = current.cause
    }
    return false
}
