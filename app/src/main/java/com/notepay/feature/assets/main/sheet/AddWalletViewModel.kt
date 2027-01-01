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
import com.notepay.domain.money.CurrencyAmountParser
import com.notepay.domain.money.Money
import com.notepay.domain.repository.TransactionRepository
import com.notepay.domain.repository.WalletReferencedByDebtException
import com.notepay.domain.repository.WalletRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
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
    private val draftStore = AddWalletDraftStore(savedStateHandle, isEditMode = walletId != null && walletId > 0L)
    private var loadedWallet: Wallet? = null

    private val _state = MutableStateFlow(draftStore.initialState)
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

                    val tz = TimeZone.currentSystemDefault()
                    val today = Clock.System.now().toLocalDateTime(tz)
                    val monthStart = LocalDate(today.year, today.month.number, 1)
                    val monthStartMs = monthStart.atStartOfDayIn(tz).toEpochMilliseconds()
                    val monthEndMs = monthStart.plus(1, DateTimeUnit.MONTH).atStartOfDayIn(tz).toEpochMilliseconds() - 1
                    val stats = transactionRepository.observeWalletStats(
                        monthStartMillis = monthStartMs,
                        monthEndMillis = monthEndMs,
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
                    _state.update { current ->
                        if (draftStore.hasRestoredDraft) {
                            current.copy(
                                usedColorKeys = usedColors,
                                currentBalance = currentBalance,
                                hasTransactions = txCount > 0,
                                transactionCount = txCount,
                                isEditMode = true,
                                banks = banks,
                                isArchived = wallet.isArchived,
                                currencyCode = if (txCount > 0) wallet.currencyCode else current.currencyCode,
                            )
                        } else {
                            current.copy(
                                name = wallet.name,
                                initialBalanceInput = CurrencyAmountParser.formatForInput(
                                    wallet.initialBalance.amountInCents,
                                    wallet.currencyCode,
                                ),
                                hasBudgetLimit = wallet.budgetLimit != null && wallet.budgetLimit.amountInCents > 0L,
                                budgetLimitInput = wallet.budgetLimit?.let {
                                    CurrencyAmountParser.formatForInput(it.amountInCents, wallet.currencyCode)
                                } ?: "",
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
                                creditLimitInput = wallet.creditLimit?.let {
                                    CurrencyAmountParser.formatForInput(it.amountInCents, wallet.currencyCode)
                                } ?: "",
                                isArchived = wallet.isArchived,
                                purpose = wallet.purpose,
                                targetAmountInput = wallet.targetAmount?.let {
                                    CurrencyAmountParser.formatForInput(it.amountInCents, wallet.currencyCode)
                                } ?: "",
                                targetDateEpochDay = wallet.targetDateEpochDay,
                                includeInTotalBalance = wallet.includeInTotalBalance,
                            )
                        }
                    }
                }
            } else {
                val usedColors = allWallets.map { it.colorKey }.toSet()
                val autoColor = WalletUiHelper.colorList.firstOrNull { it.first !in usedColors }?.first
                    ?: WalletUiHelper.colorList.first().first
                _state.update { current ->
                    if (draftStore.hasRestoredDraft) {
                        current.copy(
                            usedColorKeys = usedColors,
                            isEditMode = false,
                            banks = banks,
                        )
                    } else {
                        current.copy(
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
    }

    fun onNameChanged(name: String) {
        draftStore.sync(_state.updateAndGet { it.copy(name = name) })
    }

    fun onInitialBalanceChanged(input: String) {
        val current = _state.value
        val clean = CurrencyAmountParser.sanitizeInput(
            raw = input,
            currencyCode = current.currencyCode,
            allowNegative = current.accountNature == AccountNature.LIABILITY || input.startsWith('-'),
        )
        draftStore.sync(_state.updateAndGet { it.copy(initialBalanceInput = clean) })
    }

    fun onHasBudgetLimitChanged(hasLimit: Boolean) {
        draftStore.sync(_state.updateAndGet { it.copy(hasBudgetLimit = hasLimit) })
    }

    fun onBudgetLimitChanged(input: String) {
        val clean = CurrencyAmountParser.sanitizeInput(input, _state.value.currencyCode)
        draftStore.sync(_state.updateAndGet { it.copy(budgetLimitInput = clean) })
    }

    fun onBudgetPeriodChanged(period: BudgetPeriod) {
        draftStore.sync(_state.updateAndGet { it.copy(budgetPeriod = period) })
    }

    fun onIconChanged(iconKey: String) {
        draftStore.sync(_state.updateAndGet { it.copy(iconKey = iconKey) })
    }

    fun onColorChanged(colorKey: String) {
        draftStore.sync(_state.updateAndGet { it.copy(colorKey = colorKey, isAutoColorAssigned = false) })
    }

    fun onLinkedBankChanged(packageName: String, bin: String?) {
        draftStore.sync(_state.updateAndGet { it.copy(linkedPackageName = packageName, bankBin = bin) })
    }

    fun onAccountNumberChanged(accountNumber: String) {
        val clean = removeVietnameseAccents(accountNumber)
            .filter { it.isLetterOrDigit() }
        draftStore.sync(_state.updateAndGet { it.copy(accountNumber = clean) })
    }

    fun onAccountNameChanged(accountName: String) {
        draftStore.sync(_state.updateAndGet { it.copy(accountName = accountName) })
    }

    fun onBankSelected(bank: VietQrBank) {
        draftStore.sync(_state.updateAndGet { it.copy(bankBin = bank.bin) })
    }

    fun onNatureChanged(nature: AccountNature) {
        if (_state.value.accountNature == nature) return
        val next = _state.updateAndGet { current ->
            val newType = if (nature == AccountNature.ASSET) WalletType.CASH else WalletType.CREDIT_CARD
            current.copy(
                accountNature = nature,
                walletType = newType,
                iconKey = newType.defaultIconKey,
            )
        }
        draftStore.sync(next)
    }

    fun onWalletTypeChanged(type: WalletType) {
        val next = _state.updateAndGet {
            it.copy(
                walletType = type,
                accountNature = type.nature,
                iconKey = type.defaultIconKey,
            )
        }
        draftStore.sync(next)
    }

    fun onCurrencyChanged(currencyCode: String) {
        if (_state.value.isCurrencyLocked) return
        val next = _state.updateAndGet { current ->
            current.copy(
                currencyCode = currencyCode,
                initialBalanceInput = resanitizeForCurrency(
                    raw = current.initialBalanceInput,
                    targetCurrency = currencyCode,
                    allowNegative = current.accountNature == AccountNature.LIABILITY,
                ),
                budgetLimitInput = resanitizeForCurrency(current.budgetLimitInput, currencyCode),
                creditLimitInput = resanitizeForCurrency(current.creditLimitInput, currencyCode),
                targetAmountInput = resanitizeForCurrency(current.targetAmountInput, currencyCode),
            )
        }
        draftStore.sync(next)
    }

    private fun resanitizeForCurrency(
        raw: String,
        targetCurrency: String,
        allowNegative: Boolean = false,
    ): String {
        if (raw.isBlank()) return ""
        val trimmed = if (CurrencyAmountParser.isZeroDecimal(targetCurrency) && raw.contains('.')) {
            raw.substringBefore('.')
        } else {
            raw
        }
        return CurrencyAmountParser.sanitizeInput(trimmed, targetCurrency, allowNegative = allowNegative)
    }

    fun onCreditLimitChanged(input: String) {
        val clean = CurrencyAmountParser.sanitizeInput(input, _state.value.currencyCode)
        draftStore.sync(_state.updateAndGet { it.copy(creditLimitInput = clean) })
    }

    fun onPurposeChanged(purpose: WalletPurpose) {
        val next = _state.updateAndGet { current ->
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
        draftStore.sync(next)
    }

    fun onTargetAmountChanged(input: String) {
        val clean = CurrencyAmountParser.sanitizeInput(input, _state.value.currencyCode)
        draftStore.sync(_state.updateAndGet { it.copy(targetAmountInput = clean) })
    }

    fun onTargetDateChanged(epochDay: Long?) {
        draftStore.sync(_state.updateAndGet { it.copy(targetDateEpochDay = epochDay) })
    }

    fun onIncludeInTotalBalanceChanged(include: Boolean) {
        draftStore.sync(_state.updateAndGet { it.copy(includeInTotalBalance = include) })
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
                        if (e is WalletReferencedByDebtException) {
                            context.getString(R.string.wallet_referenced_by_debt)
                        } else {
                            e.message ?: context.getString(R.string.wallet_update_failed)
                        },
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
                val initialBalanceMoney = if (current.isEditMode && current.hasTransactions) {
                    loadedWallet?.initialBalance ?: Money.ZERO
                } else {
                    CurrencyAmountParser.parseToMoney(
                        raw = current.initialBalanceInput.trimEnd('.'),
                        currencyCode = current.currencyCode,
                        allowZero = true,
                        allowNegative = true,
                    ) ?: Money.ZERO
                }
                val initialBalanceCents = initialBalanceMoney.amountInCents
                val budgetLimit = if (current.hasBudgetLimit) {
                    val parsedLimit = CurrencyAmountParser.parseToMoney(
                        raw = current.budgetLimitInput.trimEnd('.'),
                        currencyCode = current.currencyCode,
                    )
                    if (parsedLimit != null) {
                        val periodMultiplier = when (current.budgetPeriod) {
                            BudgetPeriod.DAILY -> 30L
                            BudgetPeriod.WEEKLY -> 4L
                            BudgetPeriod.MONTHLY -> 1L
                        }
                        parsedLimit * periodMultiplier
                    } else {
                        null
                    }
                } else {
                    null
                }

                val creditLimit = if (current.walletType.isCreditCardOrLine && current.creditLimitInput.isNotBlank()) {
                    CurrencyAmountParser.parseToMoney(
                        raw = current.creditLimitInput.trimEnd('.'),
                        currencyCode = current.currencyCode,
                    )
                } else {
                    null
                }

                val targetAmount = if (current.purpose.supportsGoalTarget) {
                    CurrencyAmountParser.parseToMoney(
                        raw = current.targetAmountInput.trimEnd('.'),
                        currencyCode = current.currencyCode,
                    )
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
                draftStore.sync(null)
                _state.update { it.copy(isSaving = false) }
                _feedback.emit(
                    UiFeedback(
                        context.getString(if (current.isEditMode) R.string.wallet_updated else R.string.wallet_created),
                        type = FeedbackType.Success,
                    ),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val message = context.getString(
                    when {
                        e is WalletReferencedByDebtException -> R.string.wallet_referenced_by_debt
                        current.isEditMode -> R.string.wallet_update_failed
                        else -> R.string.wallet_create_failed
                    },
                )
                _state.update { it.copy(isSaving = false) }
                _feedback.emit(UiFeedback(message, type = FeedbackType.Error))
            }
        }
    }
}

private class AddWalletDraftStore(
    private val handle: SavedStateHandle,
    isEditMode: Boolean,
) {
    val hasRestoredDraft: Boolean = handle.get<Boolean>(KEY_HAS_DRAFT) == true

    val initialState: AddWalletUiState = if (!hasRestoredDraft) {
        AddWalletUiState(isEditMode = isEditMode)
    } else {
        val defaults = AddWalletUiState(isEditMode = isEditMode)
        defaults.copy(
            name = handle.get<String>(KEY_NAME) ?: defaults.name,
            initialBalanceInput = handle.get<String>(KEY_INITIAL_BALANCE) ?: defaults.initialBalanceInput,
            hasBudgetLimit = handle.get<Boolean>(KEY_HAS_BUDGET_LIMIT) ?: defaults.hasBudgetLimit,
            budgetLimitInput = handle.get<String>(KEY_BUDGET_LIMIT) ?: defaults.budgetLimitInput,
            budgetPeriod = handle.get<String>(KEY_BUDGET_PERIOD)
                ?.let { name -> BudgetPeriod.entries.firstOrNull { it.name == name } }
                ?: defaults.budgetPeriod,
            iconKey = handle.get<String>(KEY_ICON_KEY) ?: defaults.iconKey,
            colorKey = handle.get<String>(KEY_COLOR_KEY) ?: defaults.colorKey,
            isAutoColorAssigned = handle.get<Boolean>(KEY_AUTO_COLOR) ?: defaults.isAutoColorAssigned,
            linkedPackageName = handle.get<String>(KEY_LINKED_PACKAGE) ?: defaults.linkedPackageName,
            bankBin = handle.get<String>(KEY_BANK_BIN),
            accountNumber = handle.get<String>(KEY_ACCOUNT_NUMBER) ?: defaults.accountNumber,
            accountName = handle.get<String>(KEY_ACCOUNT_NAME) ?: defaults.accountName,
            accountNature = handle.get<String>(KEY_ACCOUNT_NATURE)
                ?.let { name -> AccountNature.entries.firstOrNull { it.name == name } }
                ?: defaults.accountNature,
            walletType = handle.get<String>(KEY_WALLET_TYPE)
                ?.let { name -> WalletType.entries.firstOrNull { it.name == name } }
                ?: defaults.walletType,
            currencyCode = handle.get<String>(KEY_CURRENCY_CODE) ?: defaults.currencyCode,
            creditLimitInput = handle.get<String>(KEY_CREDIT_LIMIT) ?: defaults.creditLimitInput,
            purpose = handle.get<String>(KEY_PURPOSE)
                ?.let { name -> WalletPurpose.entries.firstOrNull { it.name == name } }
                ?: defaults.purpose,
            targetAmountInput = handle.get<String>(KEY_TARGET_AMOUNT) ?: defaults.targetAmountInput,
            targetDateEpochDay = handle.get<Long>(KEY_TARGET_DATE),
            includeInTotalBalance = handle.get<Boolean>(KEY_INCLUDE_IN_TOTAL) ?: defaults.includeInTotalBalance,
        )
    }

    fun sync(state: AddWalletUiState?) {
        if (state == null) {
            ALL_KEYS.forEach { key -> handle.remove<Any>(key) }
            return
        }
        handle[KEY_HAS_DRAFT] = true
        handle[KEY_NAME] = state.name
        handle[KEY_INITIAL_BALANCE] = state.initialBalanceInput
        handle[KEY_HAS_BUDGET_LIMIT] = state.hasBudgetLimit
        handle[KEY_BUDGET_LIMIT] = state.budgetLimitInput
        handle[KEY_BUDGET_PERIOD] = state.budgetPeriod.name
        handle[KEY_ICON_KEY] = state.iconKey
        handle[KEY_COLOR_KEY] = state.colorKey
        handle[KEY_AUTO_COLOR] = state.isAutoColorAssigned
        handle[KEY_LINKED_PACKAGE] = state.linkedPackageName
        handle[KEY_BANK_BIN] = state.bankBin
        handle[KEY_ACCOUNT_NUMBER] = state.accountNumber
        handle[KEY_ACCOUNT_NAME] = state.accountName
        handle[KEY_ACCOUNT_NATURE] = state.accountNature.name
        handle[KEY_WALLET_TYPE] = state.walletType.name
        handle[KEY_CURRENCY_CODE] = state.currencyCode
        handle[KEY_CREDIT_LIMIT] = state.creditLimitInput
        handle[KEY_PURPOSE] = state.purpose.name
        handle[KEY_TARGET_AMOUNT] = state.targetAmountInput
        handle[KEY_TARGET_DATE] = state.targetDateEpochDay
        handle[KEY_INCLUDE_IN_TOTAL] = state.includeInTotalBalance
    }

    private companion object {
        const val KEY_HAS_DRAFT = "wallet_draft_active"
        const val KEY_NAME = "wallet_draft_name"
        const val KEY_INITIAL_BALANCE = "wallet_draft_initial_balance"
        const val KEY_HAS_BUDGET_LIMIT = "wallet_draft_has_budget_limit"
        const val KEY_BUDGET_LIMIT = "wallet_draft_budget_limit"
        const val KEY_BUDGET_PERIOD = "wallet_draft_budget_period"
        const val KEY_ICON_KEY = "wallet_draft_icon_key"
        const val KEY_COLOR_KEY = "wallet_draft_color_key"
        const val KEY_AUTO_COLOR = "wallet_draft_auto_color"
        const val KEY_LINKED_PACKAGE = "wallet_draft_linked_package"
        const val KEY_BANK_BIN = "wallet_draft_bank_bin"
        const val KEY_ACCOUNT_NUMBER = "wallet_draft_account_number"
        const val KEY_ACCOUNT_NAME = "wallet_draft_account_name"
        const val KEY_ACCOUNT_NATURE = "wallet_draft_account_nature"
        const val KEY_WALLET_TYPE = "wallet_draft_wallet_type"
        const val KEY_CURRENCY_CODE = "wallet_draft_currency_code"
        const val KEY_CREDIT_LIMIT = "wallet_draft_credit_limit"
        const val KEY_PURPOSE = "wallet_draft_purpose"
        const val KEY_TARGET_AMOUNT = "wallet_draft_target_amount"
        const val KEY_TARGET_DATE = "wallet_draft_target_date"
        const val KEY_INCLUDE_IN_TOTAL = "wallet_draft_include_in_total"

        val ALL_KEYS = listOf(
            KEY_HAS_DRAFT,
            KEY_NAME,
            KEY_INITIAL_BALANCE,
            KEY_HAS_BUDGET_LIMIT,
            KEY_BUDGET_LIMIT,
            KEY_BUDGET_PERIOD,
            KEY_ICON_KEY,
            KEY_COLOR_KEY,
            KEY_AUTO_COLOR,
            KEY_LINKED_PACKAGE,
            KEY_BANK_BIN,
            KEY_ACCOUNT_NUMBER,
            KEY_ACCOUNT_NAME,
            KEY_ACCOUNT_NATURE,
            KEY_WALLET_TYPE,
            KEY_CURRENCY_CODE,
            KEY_CREDIT_LIMIT,
            KEY_PURPOSE,
            KEY_TARGET_AMOUNT,
            KEY_TARGET_DATE,
            KEY_INCLUDE_IN_TOTAL,
        )
    }
}
