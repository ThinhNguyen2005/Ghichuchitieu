package com.notepay.core.common

import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SuspendRunCatchingTest {
    @Test
    fun `rethrows cancellation exception`() {
        val cancelled = CancellationException("cancelled")

        val thrown = runCatching {
            suspendRunCatching<Int> { throw cancelled }
        }.exceptionOrNull()

        assertSame(cancelled, thrown)
    }

    @Test
    fun `returns ordinary exception as failure`() {
        val failure = IllegalStateException("failed")

        val result = suspendRunCatching<Int> { throw failure }

        assertTrue(result.isFailure)
        assertSame(failure, result.exceptionOrNull())
    }
}
