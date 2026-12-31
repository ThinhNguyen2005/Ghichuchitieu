package com.notepay.data.backup

import com.notepay.data.datastore.AiSettingsDataStore
import com.notepay.data.local.entity.BillSplitEntity
import com.notepay.data.local.entity.DebtEntity
import com.notepay.data.local.entity.DebtPaymentEntity
import com.notepay.data.local.entity.SubscriptionEntity
import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.local.entity.WalletEntity

/** Cấu trúc JSON backup — versioned, dễ mở rộng */
data class BackupPackage(
    val version: Int = BACKUP_VERSION,
    val exportedAt: String,
    val data: BackupData,
)

data class BackupData(
    val wallets: List<WalletEntity>,
    val transactions: List<TransactionEntity>,
    val billSplits: List<BillSplitEntity>,
    val subscriptions: List<SubscriptionEntity>,
    val debts: List<DebtEntity> = emptyList(),
    val debtPayments: List<DebtPaymentEntity> = emptyList(),
    val customCategories: List<CustomCategoryDto>,
    val preferences: BackupPreferences,
)

data class CustomCategoryDto(
    val id: String,
    val displayName: String,
    val colorArgb: Long,
    val iconId: String,
    val isIncome: Boolean,
)

data class AutoCaptureBackupData(
    val autoCaptureEnabled: Boolean,
    val enabledPackages: Set<String>,
)

data class BackupPreferences(
    val themeColor: String,
    val themeCustomColor: String = "#1B7F4F",
    val themeMode: String = "system",
    val currencyCode: String = "VND",
    val currencySymbolPosition: String = "after",
    val currencyThousandSeparator: String = "dot",
    val appLanguage: String = "system",
    val liquidGlassEnabled: Boolean? = null,
    val hapticFeedbackEnabled: Boolean = true,
    val dailyReminderEnabled: Boolean = true,
    val reminderHour: Int = 20,
    val reminderMinute: Int = 30,
    val budgetAlertsEnabled: Boolean = true,
    val weeklyDigestEnabled: Boolean = true,
    val homeBackgroundPreset: String = "warm_silk",
    val homeBackgroundBlurEnabled: Boolean = false,
    val homeSmartTipsDismissed: Boolean = false,
    val homeBalanceHidden: Boolean = false,
    val monthlyBudgetCents: Long = 0L,
    val cloudAiEnabled: Boolean = true,
    val cloudModelName: String = AiSettingsDataStore.DEFAULT_MODEL,
    val smartReceiptAiEnabled: Boolean = false,
    val autoCaptureEnabled: Boolean? = null,
    val enabledPackages: Set<String>? = null,
    val categoryHabits: Map<String, Int> = emptyMap(),
    val categoryHabitStrings: Map<String, String> = emptyMap(),
    val categoryHabitStringSets: Map<String, Set<String>> = emptyMap(),
    val advisorFeedbacks: Map<String, Int> = emptyMap(),
)

const val BACKUP_VERSION = 4
internal const val BACKUP_LOCAL_SCOPE_POLICY = "DEVICE_LOCAL_ONLY"
