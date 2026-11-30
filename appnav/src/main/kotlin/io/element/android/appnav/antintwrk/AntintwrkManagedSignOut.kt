// SPDX-License-Identifier: AGPL-3.0-only
package io.element.android.appnav.antintwrk

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** One user attempt; a failed safety check never falls through to SDK logout. */
internal suspend fun antintwrkManagedSignOut(
    prepareRecovery: suspend () -> Boolean,
    logout: suspend () -> Unit,
): Boolean = try {
    if (prepareRecovery()) {
        currentCoroutineContext().ensureActive()
        logout()
        true
    } else {
        false
    }
} catch (_: TimeoutCancellationException) {
    // A guard's own deadline is retryable. Cancellation of our owner still propagates.
    currentCoroutineContext().ensureActive()
    false
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    currentCoroutineContext().ensureActive()
    false
}
