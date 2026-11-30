// SPDX-License-Identifier: AGPL-3.0-only
package io.element.android.appnav.antintwrk

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Test

class AntintwrkManagedSignOutTest {
    @Test
    fun `successful recovery precedes one SDK logout`() = runTest {
        val calls = mutableListOf<String>()
        assertThat(antintwrkManagedSignOut(
            prepareRecovery = { calls += "recovery"; true },
            logout = { calls += "logout" },
        )).isTrue()
        assertThat(calls).containsExactly("recovery", "logout").inOrder()
    }

    @Test
    fun `declined recovery never calls SDK logout`() = runTest {
        var attempts = 0
        assertThat(antintwrkManagedSignOut(
            prepareRecovery = { attempts++; false },
            logout = { error("Unsafe logout") },
        )).isFalse()
        assertThat(attempts).isEqualTo(1)
    }

    @Test
    fun `recovery failure returns for user retry without automatic second attempt`() = runTest {
        var attempts = 0
        var logouts = 0
        val prepare: suspend () -> Boolean = {
            attempts++
            check(attempts > 1)
            true
        }
        assertThat(antintwrkManagedSignOut(prepare, { logouts++ })).isFalse()
        assertThat(attempts).isEqualTo(1)
        assertThat(logouts).isEqualTo(0)
        assertThat(antintwrkManagedSignOut(prepare, { logouts++ })).isTrue()
        assertThat(attempts).isEqualTo(2)
        assertThat(logouts).isEqualTo(1)
    }

    @Test
    fun `guard deadline returns a visible retryable failure`() = runTest {
        assertThat(antintwrkManagedSignOut(
            prepareRecovery = { withTimeout(10) { delay(100); true } },
            logout = { error("Unsafe logout") },
        )).isFalse()
    }

    @Test
    fun `SDK logout failure returns for explicit retry`() = runTest {
        var attempts = 0
        val logout: suspend () -> Unit = { attempts++; check(attempts > 1) }
        assertThat(antintwrkManagedSignOut({ true }, logout)).isFalse()
        assertThat(attempts).isEqualTo(1)
        assertThat(antintwrkManagedSignOut({ true }, logout)).isTrue()
        assertThat(attempts).isEqualTo(2)
    }

    @Test
    fun `owner cancellation propagates and never logs out`() = runTest {
        val cancellation = CancellationException("synthetic lifecycle cancellation")
        val failure = runCatching {
            antintwrkManagedSignOut(
                prepareRecovery = { throw cancellation },
                logout = { error("Unsafe logout") },
            )
        }.exceptionOrNull()
        assertThat(failure).isSameInstanceAs(cancellation)
    }

    @Test
    fun `outer timeout is cancellation rather than a retryable guard deadline`() = runTest {
        val failure = runCatching {
            withTimeout(10) {
                antintwrkManagedSignOut(
                    prepareRecovery = { delay(100); true },
                    logout = { error("Unsafe logout") },
                )
            }
        }.exceptionOrNull()
        assertThat(failure).isInstanceOf(TimeoutCancellationException::class.java)
    }
}
