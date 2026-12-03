package com.notepay.feature.assets.main.sheet

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.notepay.R
import com.notepay.core.common.suspendRunCatching
import com.notepay.core.common.util.StringUtils.removeVietnameseAccents
import com.notepay.core.designsystem.feedback.FeedbackType
import com.notepay.core.designsystem.feedback.UiFeedback
import com.notepay.core.designsystem.util.WalletUiHelper
import com.notepay.data.remote.VietQrBankRepository
import com.notepay.domain.model.AccountNature
import com.notepay.domain.model.VietQrBank
import com.notepay.domain.model.Wallet
import com.notepay.domain.model.WalletPurpose
import com.notepay.domain.model.WalletType
import com.notepay.domain.money.Money
import com.notepay.domain.repository.TransactionRepository
import com.notepay.domain.repository.WalletRepository
import com.notepay.feature.transaction.form.calculator.AmountParser
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.number
import kotlinx.datetime.plus
import kotlinx.datetime.toLocalDateTime
import javax.inject.Inject
import kotlin.time.Clock

@HiltViewModel
class AddWalletViewModel @Inject constructor(
    private val walletRepository: WalletRepository,
    private val transactionRepository: TransactionRepository,
    savedStateHandle: SavedStateHandle,
    vietQrBankRepository: VietQrBankRepository,
    @param:ApplicationContext private val context: Context,
) : ViewModel() {

    private val walletId: Long? = savedStateHandle.get<Long>("id")
    private var loadedWallet: Wallet? = null

    private val _state = MutableStateFlow(AddWalletUiState())
    val state = _state.asStateFlow()

    private val _feedback = MutableSharedFlow<UiFeedback>(extraBufferCapacity = 1)
    val feedback = _feedback.asSharedFlow()

    init {
        viewModelScope.launch {
            val allWallets = walletRepository.observeAll().firstOrNull().orEmpty()
            val banks = suspendRunCatching { vietQrBankRepository.getBanks() }
                .getOrDefault(emptyList())

            if (walletId != null && walletId > 0L) {
                val wallet = walletRepository.getById(walletId)
                if (wallet != null) {
                    loadedWallet = wallet

                    val monthRange = currentMonthRange()
                    val stats = transactionRepository.observeWalletStats(
                        monthStartMillis = monthRange.first,
                        monthEndMillis = monthRange.last,
                    ).firstOrNull()?.firstOrNull { it.walletId == wallet.id }
                    val currentBalance = Money(
                        wallet.initialBalance.amountInCents +
                            (stats?.allTimeIncome?.amountInCents ?: 0L) -
                            (stats?.allTimeExpense?.amountInCents ?: 0L)
                    )

                    val usedColors = allWallets
                        .filter { it.id != wallet.id }
                        .map { it.colorKey }
                        .toSet()
                    val txCount = stats?.txCount ?: 0
                    _state.update {
                        it.copy(
                            name = wallet.name,
                            initialBalanceInput = (wallet.initialBalance.amountInCents / 100).toString(),
                            hasBudgetLimit = wallet.budgetLimit != null && wallet.budgetLimit.amountInCents > 0L,
                            budgetLimitInput = if (wallet.budgetLimit != null) (wallet.budgetLimit.amountInCents / 100).toString() else "",
                            budgetPeriod = BudgetPeriod.MONTHLY,
                            iconKey = wallet.iconKey,
                            colorKey = wallet.colorKey,
                            usedColorKeys = usedColors,
                            isAutoColorAssigned = false,
                            linkedPackageName = wallet.linkedPackageName ?: "",
                            bankBin = wallet.bankBin,
                            accountNumber = wallet.accountNumber ?: "",
                            accountName = wallet.accountName ?: "",
                            currentBalance = currentBalance,
                            hasTransactions = txCount > 0,
                            transactionCount = txCount,
                            isEditMode = true,
                            banks = banks,
                            accountNature = wallet.nature,
                            walletType = wallet.type,
                            currencyCode = wallet.currencyCode,
                            creditLimitInput = if (wallet.creditLimit != null) (wallet.creditLimit.amountInCents / 100).toString() else "",
                            isArchived = wallet.isArchived,
                            purpose = wallet.purpose,
                            targetAmountInput = wallet.targetAmount?.let { (it.amountInCents / 100).toString() } ?: "",
                            targetDateEpochDay = wallet.targetDateEpochDay,
                            includeInTotalBalance = wallet.includeInTotalBalance,
                        )
                    }
                }
            } else {
                val usedColors = allWallets.map { it.colorKey }.toSet()
                val autoColor = WalletUiHelper.colorList.firstOrNull { it.first !in usedColors }?.first
                    ?: WalletUiHelper.colorList.first().first
                _state.update {
                    it.copy(
                        colorKey = autoColor,
                        usedColorKeys = usedColors,
                        isAutoColorAssigned = true,
                        isEditMode = false,
                        banks = banks,
                    )
                }
            }
        }
    }

    fun onNameChanged(name: String) {
        _state.update { it.copy(name = name) }
    }

    private fun currentMonthRange(): LongRange {
        val tz = TimeZone.currentSystemDefault()
        val today = Clock.System.now().toLocalDateTime(tz)
        val monthStart = LocalDate(today.year, today.month.number, 1)
        val start = monthStart.atStartOfDayIn(tz).toEpochMilliseconds()
        val end = monthStart.plus(1, DateTimeUnit.MONTH).atStartOfDayIn(tz).toEpochMilliseconds() - 1
        return start..end
    }

    fun onInitialBalanceChanged(input: String) {
        val clean = input.filter(Char::isDigit).take(AmountParser.MAX_DIGITS)
        _state.update { it.copy(initialBalanceInput = clean) }
    }

    fun onHasBudgetLimitChanged(hasLimit: Boolean) {
        _state.update { it.copy(hasBudgetLimit = hasLimit) }
    }

    fun onBudgetLimitChanged(input: String) {
        val clean = input.filter(Char::isDigit).take(AmountParser.MAX_DIGITS)
        _state.update { it.copy(budgetLimitInput = clean) }
    }

    fun onBudgetPeriodChanged(period: BudgetPeriod) {
        _state.update { it.copy(budgetPeriod = period) }
    }

    fun onIconChanged(iconKey: String) {
        _state.update { it.copy(iconKey = iconKey) }
    }

    fun onColorChanged(colorKey: String) {
        _state.update { it.copy(colorKey = colorKey, isAutoColorAssigned = false) }
    }

    fun onLinkedBankChanged(packageName: String, bin: String?) {
        _state.update { it.copy(linkedPackageName = packageName, bankBin = bin) }
    }

    fun onAccountNumberChanged(accountNumber: String) {
        val clean = removeVietnameseAccents(accountNumber)
            .filter { it.isLetterOrDigit() }
        _state.update { it.copy(accountNumber = clean) }
    }

    fun onAccountNameChanged(accountName: String) {
        _state.update { it.copy(accountName = accountName) }
    }

    fun onBankSelected(bank: VietQrBank) {
        _state.update { it.copy(bankBin = bank.bin) }
    }

    fun onNatureChanged(nature: AccountNature) {
        _state.update { current ->
            if (current.accountNature == nature) return@update current
            val newType = if (nature == AccountNature.ASSET) WalletType.CASH else WalletType.CREDIT_CARD
            current.copy(
                accountNature = nature,
                walletType = newType,
                iconKey = newType.defaultIconKey,
            )
        }
    }

    fun onWalletTypeChanged(type: WalletType) {
        _state.update {
            it.copy(
                walletType = type,
                accountNature = type.nature,
                iconKey = type.defaultIconKey,
            )
        }
    }

    fun onCurrencyChanged(currencyCode: String) {
        if (_state.value.isCurrencyLocked) return
        _state.update { it.copy(currencyCode = currencyCode) }
    }

    fun onCreditLimitChanged(input: String) {
        val clean = input.filter(Char::isDigit).take(AmountParser.MAX_DIGITS)
        _state.update { it.copy(creditLimitInput = clean) }
    }

    fun onPurposeChanged(purpose: WalletPurpose) {
        _state.update { current ->
            val autoInclude = if (!current.isEditMode && purpose == WalletPurpose.BUSINESS && current.purpose != WalletPurpose.BUSINESS) {
                false
            } else if (!current.isEditMode && current.purpose == WalletPurpose.BUSINESS && purpose != WalletPurpose.BUSINESS) {
                true
            } else {
                current.includeInTotalBalance
            }
            current.copy(
                purpose = purpose,
                includeInTotalBalance = autoInclude,
            )
        }
    }

    fun onTargetAmountChanged(input: String) {
        val clean = input.filter(Char::isDigit).take(AmountParser.MAX_DIGITS)
        _state.update { it.copy(targetAmountInput = clean) }
    }

    fun onTargetDateChanged(epochDay: Long?) {
        _state.update { it.copy(targetDateEpochDay = epochDay) }
    }

    fun onIncludeInTotalBalanceChanged(include: Boolean) {
        _state.update { it.copy(includeInTotalBalance = include) }
    }

    fun archiveWallet() {
        val id = walletId ?: return
        viewModelScope.launch {
            try {
                walletRepository.setArchived(id, isArchived = true)
                _feedback.emit(
                    UiFeedback(
                        context.getString(R.string.wallet_archived_success),
                        type = FeedbackType.Success,
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _feedback.emit(
                    UiFeedback(
                        context.getString(R.string.wallet_update_failed),
                        type = FeedbackType.Error,
                    ),
                )
            }
        }
    }

    fun unarchiveWallet() {
        val id = walletId ?: return
        viewModelScope.launch {
            try {
                walletRepository.setArchived(id, isArchived = false)
                _feedback.emit(
                    UiFeedback(
                        context.getString(R.string.wallet_unarchived_success),
                        type = FeedbackType.Success,
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _feedback.emit(
                    UiFeedback(
                        context.getString(R.string.wallet_update_failed),
                        type = FeedbackType.Error,
                    ),
                )
            }
        }
    }

    fun deleteWallet() {
        val id = walletId ?: return
        viewModelScope.launch {
            try {
                walletRepository.delete(id)
                _feedback.emit(
                    UiFeedback(
                        context.getString(R.string.wallet_deleted_success),
                        type = FeedbackType.Success,
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _feedback.emit(
                    UiFeedback(
                        e.message ?: context.getString(R.string.wallet_update_failed),
                        type = FeedbackType.Error,
                    ),
                )
            }
        }
    }

    fun save() {
        val current = _state.value
        if (!current.canSave) return

        _state.update { it.copy(isSaving = true) }
        viewModelScope.launch {
            try {
                val initialBalanceCents = if (current.isEditMode && current.hasTransactions) {
                    loadedWallet?.initialBalance?.amountInCents ?: 0L
                } else {
                    current.initialBalanceInput.toLongOrNull()?.let { it * 100 } ?: 0L
                }
                val budgetLimit = if (current.hasBudgetLimit) {
                    val rawLimit = current.budgetLimitInput.toLongOrNull() ?: 0L
                    val monthlyLimit = when (current.budgetPeriod) {
                        BudgetPeriod.DAILY -> rawLimit * 30
                        BudgetPeriod.WEEKLY -> rawLimit * 4
                        BudgetPeriod.MONTHLY -> rawLimit
                    }
                    Money(monthlyLimit * 100)
                } else {
                    null
                }

                val creditLimit = if (current.walletType.isCreditCardOrLine && current.creditLimitInput.isNotBlank()) {
                    val rawLimit = current.creditLimitInput.toLongOrNull() ?: 0L
                    Money(rawLimit * 100)
                } else {
                    null
                }

                val targetAmount = if (current.purpose.supportsGoalTarget) {
                    val rawTarget = current.targetAmountInput.toLongOrNull() ?: 0L
                    if (rawTarget > 0L) Money.fromMajorUnit(rawTarget) else null
                } else {
                    null
                }
                val targetDateEpochDay = if (current.purpose.supportsGoalTarget) {
                    current.targetDateEpochDay
                } else {
                    null
                }

                val wallet = Wallet(
                    id = walletId ?: 0L,
                    name = current.name,
                    initialBalance = Money(initialBalanceCents),
                    iconKey = current.iconKey,
                    colorKey = current.colorKey,
                    isActive = loadedWallet?.isActive ?: false,
                    budgetLimit = budgetLimit,
                    linkedPackageName = current.linkedPackageName.ifBlank { null },
                    bankBin = current.bankBin,
                    accountNumber = current.accountNumber.ifBlank { null },
                    accountName = current.accountName.ifBlank { null },
                    createdAt = loadedWallet?.createdAt ?: Clock.System.now(),
                    type = current.walletType,
                    nature = current.accountNature,
                    currencyCode = current.currencyCode,
                    creditLimit = creditLimit,
                    isArchived = current.isArchived,
                    purpose = current.purpose,
                    targetAmount = targetAmount,
                    targetDateEpochDay = targetDateEpochDay,
                    includeInTotalBalance = current.includeInTotalBalance,
                )

                walletRepository.upsert(wallet)
                _state.update { it.copy(isSaving = false) }
                _feedback.emit(
                    UiFeedback(
                        context.getString(if (current.isEditMode) R.string.wallet_updated else R.string.wallet_created),
                        type = FeedbackType.Success,
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                val message = context.getString(
                    if (current.isEditMode) R.string.wallet_update_failed else R.string.wallet_create_failed,
                )
                _state.update { it.copy(isSaving = false) }
                _feedback.emit(UiFeedback(message, type = FeedbackType.Error))
            }
        }
    }
}
