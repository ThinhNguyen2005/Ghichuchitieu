package com.notepay.feature.assets.export

import android.content.Context
import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import com.notepay.MainDispatcherRule
import com.notepay.domain.export.ExportDatePreset
import com.notepay.domain.model.Category
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.model.Wallet
import com.notepay.domain.money.Money
import com.notepay.data.local.LedgerAuthority
import com.notepay.data.local.ScopedReportLedger
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.number
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import org.junit.Rule
import org.junit.Test
import kotlin.time.Clock

@OptIn(ExperimentalCoroutinesApi::class)
class ExportReportViewModelTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private val wallet = Wallet(
        id = 1L,
        name = "Main",
        initialBalance = Money.ZERO,
        iconKey = "cash",
        colorKey = "primary",
        currencyCode = "VND",
    )

    private fun txOn(id: Long, date: LocalDate, isTransfer: Boolean = false): Transaction = Transaction(
        id = id,
        amount = Money(100_000_00L),
        type = TransactionType.EXPENSE,
        category = Category.FOOD,
        note = "tx_$id",
        occurredAt = LocalDateTime(date, LocalTime(12, 0)).toInstant(TimeZone.currentSystemDefault()),
        walletId = 1L,
        isInternalTransfer = isTransfer,
    )

    @Test
    fun `ALL_TIME preset is default, spans full non-transfer history, and filters cleanly when switching presets`() = runTest {
        val today = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()).date
        val currentMonthMid = LocalDate(today.year, today.month.number, 15.coerceAtMost(today.day))
        val oldTx = txOn(1L, LocalDate(2023, 3, 10))
        val currentTx = txOn(2L, currentMonthMid)
        val ignoredOldTransfer = txOn(3L, LocalDate(2020, 1, 1), isTransfer = true)

        val permit = mockk<LedgerAuthority.Permit>()
        val ledger = mockk<ScopedReportLedger> {
            every { currentPermit() } returns permit
            every { isCurrent(permit) } returns true
            every { observe(permit) } returns flowOf(
                ScopedReportLedger.Snapshot(listOf(ignoredOldTransfer, oldTx, currentTx), listOf(wallet)),
            )
        }

        val viewModel = ExportReportViewModel(
            ledger = ledger,
            ioDispatcher = UnconfinedTestDispatcher(testScheduler),
            context = mockk<Context>(relaxed = true),
        )

        viewModel.state.test {
            val allTimeState = awaitItem().let { first ->
                if (first.availableWallets.isEmpty()) awaitItem() else first
            }
            assertThat(allTimeState.datePreset).isEqualTo(ExportDatePreset.ALL_TIME)
            assertThat(allTimeState.startDate).isEqualTo(LocalDate(2023, 3, 10))
            assertThat(allTimeState.endDate).isEqualTo(currentMonthMid)
            assertThat(allTimeState.matchingCount).isEqualTo(2)

            viewModel.selectPreset(ExportDatePreset.THIS_MONTH)
            val monthState = awaitItem()
            assertThat(monthState.datePreset).isEqualTo(ExportDatePreset.THIS_MONTH)
            assertThat(monthState.matchingCount).isEqualTo(1)

            viewModel.selectPreset(ExportDatePreset.ALL_TIME)
            val restoredAllTime = awaitItem()
            assertThat(restoredAllTime.datePreset).isEqualTo(ExportDatePreset.ALL_TIME)
            assertThat(restoredAllTime.matchingCount).isEqualTo(2)
        }
    }
}
