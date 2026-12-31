package com.notepay.feature.transaction.form

import android.content.Context
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.google.common.truth.Truth.assertThat
import com.notepay.MainDispatcherRule
import com.notepay.R
import com.notepay.ai.LocalImageScanResult
import com.notepay.ai.LocalTransactionImageScanner
import com.notepay.core.navigation.Route
import com.notepay.domain.TestData
import com.notepay.domain.model.Category
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.money.Money
import com.notepay.domain.repository.CategoryRepository
import com.notepay.domain.repository.TransactionRepository
import com.notepay.domain.repository.WalletRepository
import com.notepay.domain.usecase.AddTransactionUseCase
import com.notepay.domain.usecase.SuggestCategoryUseCase
import com.notepay.feature.transaction.component.CalcKey
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class TransactionFormProcessDeathTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private fun createViewModel(
        savedStateHandle: SavedStateHandle,
        existingTransaction: Transaction? = null,
        addTransactionUseCase: AddTransactionUseCase = mockk(relaxed = true),
        transactionRepository: TransactionRepository = mockk(relaxed = true),
        imageScanner: LocalTransactionImageScanner = mockk(relaxed = true),
    ): TransactionFormViewModel {
        val wallets = listOf(
            TestData.wallet(id = 1L, name = "Tiền mặt"),
            TestData.wallet(id = 2L, name = "Ngân hàng"),
        )
        val walletRepo = mockk<WalletRepository> {
            every { observeAll() } returns flowOf(wallets)
            every { observeActive() } returns flowOf(wallets.first())
        }
        val categoryRepo = mockk<CategoryRepository> {
            every { observeCategories() } returns flowOf(Category.getAll())
        }
        val suggestCategoryUseCase = mockk<SuggestCategoryUseCase>(relaxed = true) {
            every { suggestDetailed(any(), any()) } returns null
        }
        val context = mockk<Context>(relaxed = true) {
            every { getString(R.string.feedback_transaction_created) } returns "Created"
            every { getString(R.string.feedback_transaction_updated) } returns "Updated"
        }
        val editId = savedStateHandle.get<Long>(Route.EditTransaction.ARG_ID)
        if (existingTransaction != null && editId != null) {
            coEvery { transactionRepository.getById(editId) } returns existingTransaction
        }
        return TransactionFormViewModel(
            savedStateHandle = savedStateHandle,
            addTransactionUseCase = addTransactionUseCase,
            transactionRepository = transactionRepository,
            walletRepository = walletRepo,
            categoryRepository = categoryRepo,
            suggestCategoryUseCase = suggestCategoryUseCase,
            imageScanner = imageScanner,
            context = context,
            ioDispatcher = mainDispatcherRule.testDispatcher,
        )
    }

    private fun enterNumber(vm: TransactionFormViewModel, value: String) {
        value.forEach { ch ->
            vm.onEvent(TransactionFormUiEvent.CalcKeyPressed(CalcKey.Digit(ch.digitToInt())))
        }
    }

    @Test
    fun `recreating add viewModel restores full draft and clears it on save`() = runTest {
        val handle = SavedStateHandle()
        val addUseCase = mockk<AddTransactionUseCase>()
        val txSlot = slot<Transaction>()
        coEvery { addUseCase(capture(txSlot)) } returns Result.success(99L)

        val customDate = Instant.fromEpochMilliseconds(1_735_000_000_000L)
        val firstVm = createViewModel(savedStateHandle = handle, addTransactionUseCase = addUseCase)
        advanceUntilIdle()

        firstVm.onEvent(TransactionFormUiEvent.TypeChanged(TransactionType.INCOME))
        firstVm.onEvent(TransactionFormUiEvent.CategorySelected(Category.BONUS))
        enterNumber(firstVm, "120")
        firstVm.onEvent(TransactionFormUiEvent.CalcKeyPressed(CalcKey.Operator('+')))
        enterNumber(firstVm, "30")
        firstVm.onEvent(TransactionFormUiEvent.NoteChanged("Thưởng quý 4"))
        firstVm.onEvent(TransactionFormUiEvent.WalletChanged(2L))
        firstVm.onEvent(TransactionFormUiEvent.DateChanged(customDate))

        // Simulate Process Death by recreating ViewModel with the same SavedStateHandle
        val restoredVm = createViewModel(savedStateHandle = handle, addTransactionUseCase = addUseCase)
        advanceUntilIdle()

        val restored = restoredVm.state.value
        assertThat(restored.step).isEqualTo(TransactionFormStep.DETAILS)
        assertThat(restored.type).isEqualTo(TransactionType.INCOME)
        assertThat(restored.category).isEqualTo(Category.BONUS)
        assertThat(restored.isCategoryExplicitlySelected).isTrue()
        assertThat(restored.amountInput).isEqualTo("30")
        assertThat(restored.displayExpression).contains("+")
        assertThat(restored.amount).isEqualTo(Money.fromMajorUnit(150L))
        assertThat(restored.note).isEqualTo("Thưởng quý 4")
        assertThat(restored.walletId).isEqualTo(2L)
        assertThat(restored.occurredAt).isEqualTo(customDate)

        // Save should persist evaluated amount and clear draft keys
        restoredVm.onEvent(TransactionFormUiEvent.Save)
        advanceUntilIdle()
        assertThat(restoredVm.savedTransaction.value?.transactionId).isEqualTo(99L)
        assertThat(txSlot.captured.amount).isEqualTo(Money.fromMajorUnit(150L))

        val postSaveVm = createViewModel(savedStateHandle = handle, addTransactionUseCase = addUseCase)
        advanceUntilIdle()
        assertThat(postSaveVm.state.value.step).isEqualTo(TransactionFormStep.SELECT_CATEGORY)
        assertThat(postSaveVm.state.value.amountInput).isEmpty()
        assertThat(postSaveVm.state.value.note).isEmpty()
    }

    @Test
    fun `completed receipt scan restores parsed draft after recreation without re-scanning`() = runTest {
        val handle = SavedStateHandle()
        val imageScanner = mockk<LocalTransactionImageScanner>()
        coEvery { imageScanner.scan(any()) } returns LocalImageScanResult(
            amountInput = "85000",
            note = "Synthetic merchant",
            message = "Scanned",
            source = LocalImageScanResult.Source.OCR,
        )
        val vm = createViewModel(handle, imageScanner = imageScanner)
        vm.onEvent(TransactionFormUiEvent.CategorySelected(Category.FOOD))
        vm.onEvent(TransactionFormUiEvent.ImagePicked(mockk<Uri>(relaxed = true)))
        advanceUntilIdle()
        assertThat(vm.state.value.amount).isEqualTo(Money.fromMajorUnit(85_000L))
        vm.viewModelScope.cancel()

        val restored = createViewModel(handle, imageScanner = imageScanner)
        advanceUntilIdle()
        assertThat(restored.state.value.amount).isEqualTo(Money.fromMajorUnit(85_000L))
        assertThat(restored.state.value.note).isEqualTo("Synthetic merchant")
        assertThat(restored.state.value.category).isEqualTo(Category.FOOD)
        assertThat(restored.state.value.isImageScanning).isFalse()
        assertThat(restored.state.value.imageScanMessage).isNull()
        coVerify(exactly = 1) { imageScanner.scan(any()) }
    }

    @Test
    fun `manual draft survives a missing scan result and can be saved after recreation`() = runTest {
        val handle = SavedStateHandle()
        val imageScanner = mockk<LocalTransactionImageScanner>()
        val scanGate = CompletableDeferred<LocalImageScanResult>()
        coEvery { imageScanner.scan(any()) } coAnswers { scanGate.await() }
        val addUseCase = mockk<AddTransactionUseCase>()
        val saved = slot<Transaction>()
        coEvery { addUseCase(capture(saved)) } returns Result.success(99L)
        val vm = createViewModel(handle, addTransactionUseCase = addUseCase, imageScanner = imageScanner)
        vm.onEvent(TransactionFormUiEvent.CategorySelected(Category.COFFEE))
        vm.onEvent(TransactionFormUiEvent.ImagePicked(mockk<Uri>(relaxed = true)))
        vm.onEvent(TransactionFormUiEvent.QuickAmountSelected(32_000L))
        vm.onEvent(TransactionFormUiEvent.NoteChanged("Nhập tay"))
        scanGate.complete(LocalImageScanResult(message = "No recognized amount"))
        advanceUntilIdle()
        assertThat(vm.state.value.isImageScanning).isFalse()
        vm.viewModelScope.cancel()

        val restored = createViewModel(handle, addTransactionUseCase = addUseCase, imageScanner = imageScanner)
        advanceUntilIdle()
        restored.onEvent(TransactionFormUiEvent.Save)
        advanceUntilIdle()
        assertThat(restored.savedTransaction.value?.transactionId).isEqualTo(99L)
        assertThat(saved.captured.amount).isEqualTo(Money.fromMajorUnit(32_000L))
        assertThat(saved.captured.note).isEqualTo("Nhập tay")
        assertThat(saved.captured.category).isEqualTo(Category.COFFEE)
    }

    @Test
    fun `receipt returned after manual save does not recreate the cleared draft`() = runTest {
        val handle = SavedStateHandle()
        val imageScanner = mockk<LocalTransactionImageScanner>()
        val scanGate = CompletableDeferred<LocalImageScanResult>()
        coEvery { imageScanner.scan(any()) } coAnswers { scanGate.await() }
        val addUseCase = mockk<AddTransactionUseCase>()
        coEvery { addUseCase(any()) } returns Result.success(99L)
        val vm = createViewModel(handle, addTransactionUseCase = addUseCase, imageScanner = imageScanner)
        vm.onEvent(TransactionFormUiEvent.CategorySelected(Category.COFFEE))
        vm.onEvent(TransactionFormUiEvent.QuickAmountSelected(32_000L))
        vm.onEvent(TransactionFormUiEvent.ImagePicked(mockk<Uri>(relaxed = true)))
        vm.onEvent(TransactionFormUiEvent.Save)
        advanceUntilIdle()
        assertThat(vm.savedTransaction.value?.transactionId).isEqualTo(99L)

        scanGate.complete(LocalImageScanResult(amountInput = "85000", note = "Synthetic merchant", message = "Scanned"))
        advanceUntilIdle()
        vm.viewModelScope.cancel()
        val restored = createViewModel(handle)
        advanceUntilIdle()
        assertThat(restored.state.value.step).isEqualTo(TransactionFormStep.SELECT_CATEGORY)
        assertThat(restored.state.value.amount).isNull()
        assertThat(restored.state.value.note).isEmpty()
    }

    @Test
    fun `receipt returned after form cancellation does not create a saved draft`() = runTest {
        val handle = SavedStateHandle()
        val scanner = mockk<LocalTransactionImageScanner>()
        val scanStarted = CompletableDeferred<Continuation<LocalImageScanResult>>()
        coEvery { scanner.scan(any()) } coAnswers { suspendCoroutine { scanStarted.complete(it) } }
        val vm = createViewModel(handle, imageScanner = scanner)
        vm.onEvent(TransactionFormUiEvent.ImagePicked(mockk<Uri>(relaxed = true)))
        val completeScan = scanStarted.await()
        vm.viewModelScope.cancel()
        completeScan.resume(LocalImageScanResult(amountInput = "85000", note = "Synthetic merchant", message = "Scanned"))
        advanceUntilIdle()

        val restored = createViewModel(handle)
        advanceUntilIdle()
        assertThat(restored.state.value.step).isEqualTo(TransactionFormStep.SELECT_CATEGORY)
        assertThat(restored.state.value.amount).isNull()
        assertThat(restored.state.value.note).isEmpty()
    }

    @Test
    fun `recreating edit viewModel keeps user edits without DB reload clobbering draft`() = runTest {
        val originalDate = Instant.fromEpochMilliseconds(1_730_000_000_000L)
        val editedDate = Instant.fromEpochMilliseconds(1_731_000_000_000L)
        val existing = TestData.transaction(
            id = 42L,
            amount = Money.fromMajorUnit(50_000L),
            type = TransactionType.EXPENSE,
            category = Category.FOOD,
            note = "Cơm cũ",
            walletId = 1L,
            occurredAt = originalDate,
        )
        val txRepo = mockk<TransactionRepository>(relaxed = true)
        val handle = SavedStateHandle(mapOf(Route.EditTransaction.ARG_ID to 42L))

        val firstVm = createViewModel(
            savedStateHandle = handle,
            existingTransaction = existing,
            transactionRepository = txRepo,
        )
        advanceUntilIdle()

        firstVm.onEvent(TransactionFormUiEvent.BackspaceLong)
        enterNumber(firstVm, "85000")
        firstVm.onEvent(TransactionFormUiEvent.CategorySelected(Category.COFFEE))
        firstVm.onEvent(TransactionFormUiEvent.NoteChanged("Cà phê mới"))
        firstVm.onEvent(TransactionFormUiEvent.DateChanged(editedDate))

        // Process Death in Edit mode: DB still has original values, must not clobber draft
        val restoredVm = createViewModel(
            savedStateHandle = handle,
            existingTransaction = existing,
            transactionRepository = txRepo,
        )
        advanceUntilIdle()

        val state = restoredVm.state.value
        assertThat(state.isEditMode).isTrue()
        assertThat(state.isLoading).isFalse()
        assertThat(state.amount).isEqualTo(Money.fromMajorUnit(85_000L))
        assertThat(state.category).isEqualTo(Category.COFFEE)
        assertThat(state.note).isEqualTo("Cà phê mới")
        assertThat(state.occurredAt).isEqualTo(editedDate)

        restoredVm.onEvent(TransactionFormUiEvent.Save)
        advanceUntilIdle()
        coVerify(exactly = 1) {
            txRepo.upsert(
                match { updated ->
                    updated.id == 42L &&
                        updated.amount == Money.fromMajorUnit(85_000L) &&
                        updated.category == Category.COFFEE &&
                        updated.note == "Cà phê mới"
                },
            )
        }
    }
}
