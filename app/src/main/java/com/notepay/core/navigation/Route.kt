package com.notepay.core.navigation

import android.net.Uri

sealed interface Route {
    val path: String

    data object Welcome : Route { override val path = "welcome" }
    data object Home : Route { override val path = "home" }
    data object AddTransaction : Route {
        override val path = "add-transaction"
        const val ROUTE = "add-transaction?launchScan={launchScan}"
        const val ARG_LAUNCH_SCAN = "launchScan"
        fun withScan(): String = "add-transaction?launchScan=true"
    }
    data object TransactionList : Route { override val path = "list" }
    data object Stats : Route { override val path = "stats" }
    data object BillSplit : Route {
        override val path = "bill-split"
        const val ROUTE = "bill-split?showCreate={showCreate}&transactionId={transactionId}"
        const val ARG_SHOW_CREATE = "showCreate"
        const val ARG_TRANSACTION_ID = "transactionId"

        fun withCreate(transactionId: Long? = null): String =
            if (transactionId != null && transactionId > 0L) {
                "$path?$ARG_SHOW_CREATE=true&$ARG_TRANSACTION_ID=$transactionId"
            } else {
                "$path?$ARG_SHOW_CREATE=true"
            }
    }
    data object Subscription : Route {
        override val path = "subscription"
        const val ROUTE =
            "subscription?showCreate={showCreate}&prefillName={prefillName}&prefillAmountCents={prefillAmountCents}"
        const val ARG_SHOW_CREATE = "showCreate"
        const val ARG_PREFILL_NAME = "prefillName"
        const val ARG_PREFILL_AMOUNT_CENTS = "prefillAmountCents"

        fun withCreate(
            prefillName: String? = null,
            prefillAmountCents: Long? = null,
        ): String {
            val params = buildList {
                add("$ARG_SHOW_CREATE=true")
                prefillName?.trim()?.takeIf { it.isNotEmpty() }?.let { name ->
                    add("$ARG_PREFILL_NAME=${Uri.encode(name)}")
                }
                prefillAmountCents?.takeIf { it > 0L }?.let { cents ->
                    add("$ARG_PREFILL_AMOUNT_CENTS=$cents")
                }
            }
            return "$path?${params.joinToString("&")}"
        }
    }
    data object Assets : Route { override val path = "assets" }
    data object AddWallet : Route { override val path = "add-wallet" }
    data class EditWallet(val id: Long) : Route {
        override val path = "edit-wallet/$id"
        companion object {
            const val ROUTE = "edit-wallet/{id}"
            const val ARG_ID = "id"
        }
    }
    data class SharedWalletMembers(val walletId: Long) : Route {
        override val path = "shared-wallet-members/$walletId"
        companion object {
            const val ROUTE = "shared-wallet-members/{walletId}"
            const val ARG_WALLET_ID = "walletId"
        }
    }
    data object Utilities : Route { override val path = "utilities" }
    data object DebtManagement : Route {
        override val path = "debt-management"
        const val ROUTE = "debt-management?showCreate={showCreate}"
        const val ARG_SHOW_CREATE = "showCreate"
        fun withCreate(): String = "debt-management?showCreate=true"
    }
    data class DebtDetail(val id: Long) : Route {
        override val path = "debt-detail/$id"
        companion object {
            const val ROUTE = "debt-detail/{id}"
            const val ARG_ID = "id"
        }
    }
    data object AddDummy : Route { override val path = "add-dummy" }
    data object About : Route { override val path = "about" }
    data object NotificationSettings : Route { override val path = "notification-settings" }
    data object BackupRestore : Route { override val path = "backup-restore" }
    data object CurrencySettings : Route { override val path = "currency-settings" }
    data object CurrencyConverter : Route { override val path = "currency-converter" }
    data object CategoryManagement : Route { override val path = "category-management" }
    data object AppearanceLanguage : Route { override val path = "appearance-language" }
    data object AiSettings : Route { override val path = "ai-settings" }
    data class EditTransaction(val id: Long) : Route {
        override val path = "edit-transaction/$id"
        companion object {
            const val ROUTE = "edit-transaction/{id}"
            const val ARG_ID = "id"
        }
    }
    data class TransactionDetail(val id: Long) : Route {
        override val path = "transaction-detail/$id"
        companion object {
            const val ROUTE = "transaction-detail/{id}"
            const val ARG_ID = "id"
        }
    }
    data class DebtorDetail(val name: String) : Route {
        override val path = "debtor-detail/${Uri.encode(name)}"
        companion object {
            const val ROUTE = "debtor-detail/{name}"
            const val ARG_NAME = "name"
        }
    }
}
