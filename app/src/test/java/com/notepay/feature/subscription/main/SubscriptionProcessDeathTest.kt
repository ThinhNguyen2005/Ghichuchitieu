package com.notepay.feature.subscription.main

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import com.google.common.truth.Truth.assertThat
import com.notepay.MainDispatcherRule
import com.notepay.R
import com.notepay.domain.repository.SubscriptionRepository
import com.notepay.domain.repository.TransactionRepository
import kotlinx.coroutines.CompletableDeferred
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SubscriptionProcessDeathTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @Test
    fun `recreating SubscriptionViewModel with SavedStateHandle restores open dialog and draft fields`() {
        val handle = SavedStateHandle()
        val firstVm = createViewModel(handle)
        val targetDueEpochMs = 1_900_000_000_000L

        firstVm.showAddDialog()
        firstVm.onNameChanged("Netflix Premium")
        firstVm.onAmountChanged("260000")
        firstVm.onRepeatMonthsChanged(3)
        firstVm.onRemindDaysChanged(5)
        firstVm.onNoteChanged("Gói gia đình")
        firstVm.onCategoryChanged("entertainment")
        firstVm.onNextDueDateChanged(targetDueEpochMs)

        val restoredVm = createViewModel(handle)
        val restored = restoredVm.dialogState.value
        assertThat(restored.isVisible).isTrue()
        assertThat(restored.name).isEqualTo("Netflix Premium")
        assertThat(restored.amountInput).isEqualTo("260000")
        assertThat(restored.repeatMonths).isEqualTo(3)
        assertThat(restored.remindDaysBefore).isEqualTo(5)
        assertThat(restored.note).isEqualTo("Gói gia đình")
        assertThat(restored.category).isEqualTo("entertainment")
        assertThat(restored.nextDueEpochMs).isEqualTo(targetDueEpochMs)
    }

    @Test
    fun `dismissAddDialog clears SavedStateHandle so recreate stays hidden with default draft`() {
        val handle = SavedStateHandle()
        val firstVm = createViewModel(handle)

        firstVm.showAddDialog()
        firstVm.onNameChanged("Spotify")
        firstVm.onAmountChanged("59000")
        firstVm.onRepeatMonthsChanged(6)
        firstVm.onRemindDaysChanged(7)
        firstVm.onNoteChanged("Nhạc hàng tháng")
        firstVm.onCategoryChanged("music")
        firstVm.dismissAddDialog()

        val restoredVm = createViewModel(handle)
        val restored = restoredVm.dialogState.value
        assertThat(restored.isVisible).isFalse()
        assertThat(restored.name).isEmpty()
        assertThat(restored.amountInput).isEmpty()
        assertThat(restored.repeatMonths).isEqualTo(1)
        assertThat(restored.remindDaysBefore).isEqualTo(3)
        assertThat(restored.note).isEmpty()
        assertThat(restored.category).isEqualTo("subscription")
    }

    @Test
    fun `successful saveSubscription clears SavedStateHandle so recreate stays hidden`() = runTest {
        val handle = SavedStateHandle()
        val subRepo = mockk<SubscriptionRepository>(relaxed = true) {
            every { observeAll() } returns flowOf(emptyList())
            every { observeUpcoming(any()) } returns flowOf(emptyList())
            coEvery { upsert(any()) } returns 1L
        }
        val firstVm = createViewModel(handle, subscriptionRepository = subRepo)

        firstVm.showAddDialog()
        firstVm.onNameChanged("iCloud+")
        firstVm.onAmountChanged("19000")
        firstVm.onNoteChanged("200GB")
        firstVm.saveSubscription()
        runCurrent()

        val restoredVm = createViewModel(handle, subscriptionRepository = subRepo)
        val restored = restoredVm.dialogState.value
        assertThat(restored.isVisible).isFalse()
        assertThat(restored.name).isEmpty()
        assertThat(restored.amountInput).isEmpty()
        assertThat(restored.note).isEmpty()
    }

    @Test
    fun `save prevents duplicates and completion preserves a newer draft`() = runTest {
        val saved = CompletableDeferred<Long>()
        val repository = mockk<SubscriptionRepository>(relaxed = true) {
            every { observeAll() } returns flowOf(emptyList())
            every { observeUpcoming(any()) } returns flowOf(emptyList())
            coEvery { upsert(any()) } coAnswers { saved.await() }
        }
        val handle = SavedStateHandle()
        val viewModel = createViewModel(handle, repository)

        viewModel.showAddDialog()
        viewModel.onNameChanged("Netflix")
        viewModel.onAmountChanged("129000")
        viewModel.saveSubscription()
        val restored = createViewModel(handle, repository).dialogState.value
        assertThat(restored.isVisible).isFalse()
        assertThat(restored.name).isEmpty()
        viewModel.saveSubscription()
        runCurrent()
        viewModel.showAddDialog()
        viewModel.onNameChanged("Spotify")
        viewModel.onAmountChanged("59000")

        saved.complete(1L)
        runCurrent()

        assertThat(viewModel.dialogState.value.isVisible).isTrue()
        assertThat(viewModel.dialogState.value.name).isEqualTo("Spotify")
        coVerify(exactly = 1) { repository.upsert(any()) }
    }

    private fun createViewModel(
        savedStateHandle: SavedStateHandle,
        subscriptionRepository: SubscriptionRepository = mockk(relaxed = true) {
            every { observeAll() } returns flowOf(emptyList())
            every { observeUpcoming(any()) } returns flowOf(emptyList())
        },
    ): SubscriptionViewModel {
        val txRepo = mockk<TransactionRepository>(relaxed = true) {
            every { observeAll() } returns flowOf(emptyList())
        }
        val context = mockk<Context>(relaxed = true) {
            every { getString(R.string.feedback_subscription_saved) } returns "Saved"
            every { getString(R.string.feedback_subscription_save_failed) } returns "Save failed"
            every { getString(R.string.action_retry) } returns "Retry"
        }
        return SubscriptionViewModel(
            subscriptionRepository = subscriptionRepository,
            transactionRepository = txRepo,
            context = context,
            savedStateHandle = savedStateHandle,
        )
    }
}
