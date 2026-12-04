package com.notepay.feature.stats.main

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import com.google.common.truth.Truth.assertThat
import com.notepay.domain.model.Category
import com.notepay.domain.money.Money
import com.notepay.domain.repository.SubscriptionRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

class StatsSubscriptionFormDelegateTest {

    @Test
    fun `recreated delegate restores visible subscription draft`() = runTest {
        val savedStateHandle = SavedStateHandle()
        val first = createDelegate(this, savedStateHandle)
        first.show(
            DetectedSubscription(
                name = "Netflix",
                amount = Money.fromMajorUnit(129_000L),
                category = Category.ENTERTAINMENT,
                possibleNextDueDate = 1_900_000_000_000L,
            ),
        )
        first.updateAmount("159000")
        first.updateRepeatMonths(3)
        first.updateRemindDays(5)
        first.updateNote("Gia đình")

        val restored = createDelegate(this, savedStateHandle).addSubForm.value

        assertThat(restored.isVisible).isTrue()
        assertThat(restored.name).isEqualTo("Netflix")
        assertThat(restored.amountInput).isEqualTo("159000")
        assertThat(restored.repeatMonths).isEqualTo(3)
        assertThat(restored.remindDaysBefore).isEqualTo(5)
        assertThat(restored.note).isEqualTo("Gia đình")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `save prevents duplicates and completion preserves a newer draft`() = runTest {
        val saved = CompletableDeferred<Long>()
        val repository = mockk<SubscriptionRepository>(relaxed = true) {
            coEvery { upsert(any()) } coAnswers { saved.await() }
        }
        val savedStateHandle = SavedStateHandle()
        val delegate = createDelegate(this, savedStateHandle, repository)
        delegate.show(detectedSubscription("Netflix"))

        delegate.save()
        val restored = createDelegate(this, savedStateHandle, repository).addSubForm.value
        assertThat(restored.isVisible).isFalse()
        assertThat(restored.name).isEmpty()
        delegate.save()
        runCurrent()
        delegate.show(detectedSubscription("Spotify"))

        saved.complete(1L)
        runCurrent()

        assertThat(delegate.addSubForm.value.isVisible).isTrue()
        assertThat(delegate.addSubForm.value.name).isEqualTo("Spotify")
        coVerify(exactly = 1) { repository.upsert(any()) }
    }

    private fun detectedSubscription(name: String) = DetectedSubscription(
        name = name,
        amount = Money.fromMajorUnit(129_000L),
        category = Category.ENTERTAINMENT,
        possibleNextDueDate = 1_900_000_000_000L,
    )

    private fun createDelegate(
        scope: CoroutineScope,
        savedStateHandle: SavedStateHandle,
        repository: SubscriptionRepository = mockk(relaxed = true),
    ) = StatsSubscriptionFormDelegate(
        scope = scope,
        context = mockk<Context>(relaxed = true),
        subscriptionRepo = repository,
        emitFeedback = {},
        savedStateHandle = savedStateHandle,
    )
}
