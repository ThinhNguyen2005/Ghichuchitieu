package com.notepay.domain.usecase

import com.google.common.truth.Truth.assertThat
import com.notepay.domain.repository.BillSplitRepository
import com.notepay.domain.usecase.billsplit.SettleBillSplitsUseCase
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertFailsWith
import kotlin.time.Instant

class SettleBillSplitsUseCaseTest {

    private val billSplitRepository = mockk<BillSplitRepository>()
    private val useCase = SettleBillSplitsUseCase(billSplitRepository)
    private val paidAt = Instant.fromEpochMilliseconds(1_700_000_000_000L)

    @Test
    fun `delegates one atomic settlement repository operation with requested timestamp`() = runTest {
        val ids = listOf(1L, 2L, 3L)
        coEvery { billSplitRepository.settleSplitsAtomically(ids, paidAt) } returns 2

        val result = useCase(ids, paidAt = paidAt)

        assertThat(result.getOrNull()).isEqualTo(2)
        coVerify(exactly = 1) { billSplitRepository.settleSplitsAtomically(ids, paidAt) }
        coVerify(exactly = 0) { billSplitRepository.markAsPaid(any(), any()) }
    }

    @Test
    fun `reports zero when every split is already paid`() = runTest {
        val ids = listOf(9L)
        coEvery { billSplitRepository.settleSplitsAtomically(ids, paidAt) } returns 0

        val result = useCase(ids, paidAt = paidAt)

        assertThat(result.getOrNull()).isEqualTo(0)
        coVerify(exactly = 1) { billSplitRepository.settleSplitsAtomically(ids, paidAt) }
    }

    @Test
    fun `returns failure when atomic settlement throws`() = runTest {
        val ids = listOf(5L, 6L)
        coEvery { billSplitRepository.settleSplitsAtomically(ids, paidAt) } throws
            IllegalStateException("db write failed")

        val result = useCase(ids, paidAt = paidAt)

        assertThat(result.isFailure).isTrue()
        assertThat(result.exceptionOrNull()).hasMessageThat().contains("db write failed")
    }

    @Test
    fun `preserves CancellationException`() = runTest {
        coEvery { billSplitRepository.settleSplitsAtomically(any(), any()) } throws
            CancellationException("cancelled")

        assertFailsWith<CancellationException> {
            useCase(listOf(1L), paidAt = paidAt)
        }
    }
}
