package com.notepay.feature.transaction.natural

import android.content.Context
import android.content.res.Resources
import androidx.lifecycle.SavedStateHandle
import com.google.common.truth.Truth.assertThat
import com.notepay.MainDispatcherRule
import com.notepay.R
import com.notepay.ai.HybridNaturalTransactionParser
import com.notepay.domain.TestData
import com.notepay.domain.model.Category
import com.notepay.domain.model.TransactionType
import com.notepay.domain.natural.NaturalParseResult
import com.notepay.domain.natural.NaturalParseSource
import com.notepay.domain.natural.NaturalTransactionDraft
import com.notepay.domain.repository.CategoryRepository
import com.notepay.domain.repository.WalletRepository
import com.notepay.domain.usecase.AddTransactionUseCase
import com.notepay.domain.usecase.SuggestCategoryUseCase
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NaturalEntryProcessDeathTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private fun createViewModel(
        savedStateHandle: SavedStateHandle,
        parser: HybridNaturalTransactionParser = mockk(relaxed = true),
        addTransactionUseCase: AddTransactionUseCase = mockk(relaxed = true),
    ): NaturalEntryViewModel {
        val wallets = listOf(
            TestData.wallet(id = 1L, name = "Ví 1"),
            TestData.wallet(id = 2L, name = "Ví 2"),
        )
        val walletRepo = mockk<WalletRepository> {
            every { observeAll() } returns flowOf(wallets)
            every { observeActive() } returns flowOf(wallets.first())
        }
        val categoryRepo = mockk<CategoryRepository> {
            every { observeCategories() } returns flowOf(Category.getAll())
        }
        every { parser.isAiConfiguredFlow } returns flowOf(true)
        val mockResources = mockk<Resources>(relaxed = true) {
            every {
                getQuantityString(R.plurals.natural_entry_saved_batch, any(), *anyVararg())
            } returns "Saved batch"
        }
        val context = mockk<Context>(relaxed = true) {
            every { resources } returns mockResources
        }
        return NaturalEntryViewModel(
            addTransactionUseCase = addTransactionUseCase,
            walletRepository = walletRepo,
            categoryRepository = categoryRepo,
            suggestCategoryUseCase = mockk<SuggestCategoryUseCase>(relaxed = true),
            hybridNaturalParser = parser,
            context = context,
            ioDispatcher = mainDispatcherRule.testDispatcher,
            savedStateHandle = savedStateHandle,
        )
    }

    @Test
    fun `recreating viewModel restores rawInput parsed drafts source and wallet across process death`() = runTest {
        val parser = mockk<HybridNaturalTransactionParser>(relaxed = true)
        val customCategory = Category(
            id = "CUSTOM_GYM",
            displayName = "Phòng tập",
            colorArgb = 0xFF4DB6ACL,
            isIncome = false,
            isCustom = true,
            iconId = "category_sports",
        )
        val draft1 = NaturalTransactionDraft(
            id = "d1",
            amountVnd = 45_000L,
            type = TransactionType.EXPENSE,
            category = Category.FOOD,
            note = "Ăn trưa",
            date = LocalDate(2026, 12, 4),
            confidence = 0.9f,
        )
        val draft2 = NaturalTransactionDraft(
            id = "d2",
            amountVnd = 350_000L,
            type = TransactionType.EXPENSE,
            category = customCategory,
            note = "Thẻ gym",
            date = LocalDate(2026, 12, 4),
            confidence = 0.85f,
        )
        every { parser.parseOnDevice("an trua 45k the gym 350k") } returns NaturalParseResult(
            drafts = listOf(draft1, draft2),
            confidence = 0.88f,
            needsAiFallback = false,
            source = NaturalParseSource.ON_DEVICE,
        )

        val handle = SavedStateHandle()
        val firstVm = createViewModel(savedStateHandle = handle, parser = parser)
        advanceUntilIdle()

        firstVm.onWalletSelected(2L)
        firstVm.onInputChanged("an trua 45k the gym 350k")
        val editedDraft1 = draft1.copy(amountVnd = 50_000L, note = "Cơm sườn")
        firstVm.onUpdateDraft(editedDraft1)

        // Simulate Process Death (e.g. while external voice RecognizerIntent was active)
        val restoredVm = createViewModel(savedStateHandle = handle, parser = parser)
        advanceUntilIdle()

        val state = restoredVm.state.value
        assertThat(state.rawInput).isEqualTo("an trua 45k the gym 350k")
        assertThat(state.selectedWalletId).isEqualTo(2L)
        assertThat(state.drafts).containsExactly(editedDraft1, draft2).inOrder()
        assertThat(state.source).isEqualTo(NaturalParseSource.ON_DEVICE)
    }

    @Test
    fun `committing drafts clears persisted input and drafts from SavedStateHandle`() = runTest {
        val parser = mockk<HybridNaturalTransactionParser>(relaxed = true)
        val draft = NaturalTransactionDraft(
            id = "d1",
            amountVnd = 35_000L,
            type = TransactionType.EXPENSE,
            category = Category.COFFEE,
            note = "Cà phê sữa",
            date = LocalDate(2026, 12, 4),
            confidence = 0.95f,
        )
        every { parser.parseOnDevice(any()) } returns NaturalParseResult(
            drafts = listOf(draft),
            confidence = 0.95f,
            needsAiFallback = false,
            source = NaturalParseSource.ON_DEVICE,
        )
        val addUseCase = mockk<AddTransactionUseCase> {
            coEvery { this@mockk.invoke(any()) } returns Result.success(1L)
        }

        val handle = SavedStateHandle()
        val vm = createViewModel(
            savedStateHandle = handle,
            parser = parser,
            addTransactionUseCase = addUseCase,
        )
        advanceUntilIdle()

        vm.onInputChanged("ca phe sua 35k")
        vm.onSaveAllDrafts()
        advanceUntilIdle()

        val freshVm = createViewModel(
            savedStateHandle = handle,
            parser = parser,
            addTransactionUseCase = addUseCase,
        )
        advanceUntilIdle()

        assertThat(freshVm.state.value.rawInput).isEmpty()
        assertThat(freshVm.state.value.drafts).isEmpty()
    }
}
