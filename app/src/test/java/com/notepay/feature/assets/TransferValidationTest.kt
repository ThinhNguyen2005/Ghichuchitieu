package com.notepay.feature.assets

import com.google.common.truth.Truth.assertThat
import com.notepay.domain.model.SharedWalletRole
import com.notepay.domain.model.Wallet
import com.notepay.domain.money.Money
import com.notepay.feature.assets.main.TransferError
import com.notepay.feature.assets.main.TransferValidation
import com.notepay.feature.assets.main.WalletAssetItem
import com.notepay.feature.assets.main.parseCurrencyAmount
import com.notepay.feature.assets.main.parseWholeVnd
import com.notepay.feature.assets.main.validateTransfer
import org.junit.Test
import java.math.BigDecimal

class TransferValidationTest {

    private val wallets = listOf(
        asset(id = 1, name = "Tiền mặt", balanceVnd = 500_000),
        asset(id = 2, name = "Ngân hàng", balanceVnd = 100_000),
    )

    @Test
    fun `validateTransfer accepts a distinct pair with a positive amount`() {
        val result = validateTransfer(
            fromWalletId = 1,
            toWalletId = 2,
            amountInput = "5000",
            wallets = wallets,
        )

        assertThat(result).isInstanceOf(TransferValidation.Valid::class.java)
        val valid = result as TransferValidation.Valid
        assertThat(valid.from.wallet.id).isEqualTo(1L)
        assertThat(valid.to.wallet.id).isEqualTo(2L)
        assertThat(valid.amount).isEqualTo(Money(500_000))
        assertThat(valid.outgoingAmount).isEqualTo(Money(500_000))
        assertThat(valid.incomingAmount).isEqualTo(Money(500_000))
    }

    @Test
    fun `validateTransfer rejects invalid wallet pairs and amounts`() {
        data class Case(
            val fromId: Long?,
            val toId: Long?,
            val amount: String,
            val walletError: TransferError?,
            val amountError: TransferError?,
        )
        listOf(
            Case(1, 1, "5000", TransferError.InvalidWalletPair, null),
            Case(99, 2, "5000", TransferError.InvalidWalletPair, null),
            Case(null, 2, "5000", TransferError.InvalidWalletPair, null),
            Case(1, 2, "", null, TransferError.InvalidAmount),
            Case(1, 1, "0", TransferError.InvalidWalletPair, TransferError.InvalidAmount),
        ).forEach { c ->
            val validation = validateTransfer(c.fromId, c.toId, c.amount, wallets)
            assertThat(validation).isInstanceOf(TransferValidation.Invalid::class.java)
            val invalid = validation as TransferValidation.Invalid
            assertThat(invalid.walletError).isEqualTo(c.walletError)
            assertThat(invalid.amountError).isEqualTo(c.amountError)
        }
    }

    @Test
    fun `parseWholeVnd and parseCurrencyAmount support zero-decimal and 2-decimal currencies`() {
        assertThat(parseWholeVnd("5000")).isEqualTo(Money(500_000))
        listOf("0", "-5", "", "12a", "12.50", Long.MAX_VALUE.toString()).forEach { raw ->
            assertThat(parseWholeVnd(raw)).isNull()
        }

        assertThat(parseCurrencyAmount("12.50", "USD")).isEqualTo(Money(1_250L))
        assertThat(parseCurrencyAmount("12,50", "EUR")).isEqualTo(Money(1_250L))
        assertThat(parseCurrencyAmount("0.50", "USD")).isEqualTo(Money(50L))
        assertThat(parseCurrencyAmount("12", "USD")).isEqualTo(Money(1_200L))
        assertThat(parseCurrencyAmount("1500", "JPY")).isEqualTo(Money(150_000L))
        listOf("12.505", "0.00", "-1.00", "", "99999999999999999.99").forEach { raw ->
            assertThat(parseCurrencyAmount(raw, "USD")).isNull()
        }
        assertThat(parseCurrencyAmount("12.50", "JPY")).isNull()
    }

    @Test
    fun `validateTransfer converts cross-currency transfers and rejects missing rates`() {
        val fxWallets = listOf(
            asset(id = 1, name = "USD", balanceVnd = 500, currencyCode = "USD"),
            asset(id = 2, name = "VND", balanceVnd = 100_000, currencyCode = "VND"),
        )
        val rates = mapOf("USD" to BigDecimal("0.00004"))

        val validResult = validateTransfer(
            fromWalletId = 1,
            toWalletId = 2,
            amountInput = "12.50",
            wallets = fxWallets,
            rates = rates,
        )
        assertThat(validResult).isInstanceOf(TransferValidation.Valid::class.java)
        val valid = validResult as TransferValidation.Valid
        assertThat(valid.outgoingAmount).isEqualTo(Money(1_250L))
        assertThat(valid.incomingAmount).isEqualTo(Money(31_250_000L))

        val missingRate = validateTransfer(
            fromWalletId = 1,
            toWalletId = 2,
            amountInput = "12.50",
            wallets = fxWallets,
            rates = null,
        )
        assertThat(missingRate).isInstanceOf(TransferValidation.Invalid::class.java)
        assertThat((missingRate as TransferValidation.Invalid).rateError)
            .isEqualTo(TransferError.MissingExchangeRate)
    }

    @Test
    fun `validateTransfer rejects VIEWER shared wallets on source or target`() {
        val viewerWallet = asset(
            id = 1,
            name = "Ví chung (Xem)",
            balanceVnd = 500_000,
            isShared = true,
            sharedRole = SharedWalletRole.VIEWER,
        )
        val editorWallet = asset(
            id = 2,
            name = "Ví chung (Sửa)",
            balanceVnd = 500_000,
            isShared = true,
            sharedRole = SharedWalletRole.EDITOR,
        )
        val personalWallet = asset(id = 3, name = "Cá nhân", balanceVnd = 500_000)
        val list = listOf(viewerWallet, editorWallet, personalWallet)

        val fromViewer = validateTransfer(1, 3, "50000", list) as TransferValidation.Invalid
        assertThat(fromViewer.permissionError).isEqualTo(TransferError.PermissionDenied)

        val toViewer = validateTransfer(3, 1, "50000", list) as TransferValidation.Invalid
        assertThat(toViewer.permissionError).isEqualTo(TransferError.PermissionDenied)

        val fromEditor = validateTransfer(2, 3, "50000", list) as TransferValidation.Invalid
        assertThat(fromEditor.permissionError).isEqualTo(TransferError.SharedTransferUnsupported)
    }

    @Test
    fun `only local transfers are admitted until shared pair writes are atomic`() {
        val personal = asset(id = 1, name = "Personal", balanceVnd = 500_000)
        val secondPersonal = asset(id = 2, name = "Local target", balanceVnd = 500_000)
        val editor = asset(id = 3, name = "Editor", balanceVnd = 500_000, isShared = true, sharedRole = SharedWalletRole.EDITOR)
        val owner = asset(id = 4, name = "Owner", balanceVnd = 500_000, isShared = true, sharedRole = SharedWalletRole.OWNER)
        val formerlyRemote = asset(id = 5, name = "Legacy remote", balanceVnd = 500_000, remoteId = "legacy-remote")
        val list = listOf(personal, secondPersonal, editor, owner, formerlyRemote)

        assertThat(validateTransfer(1, 2, "50000", list)).isInstanceOf(TransferValidation.Valid::class.java)
        for ((from, to) in listOf(3L to 1L, 1L to 3L, 4L to 1L, 1L to 4L, 3L to 4L, 5L to 1L, 1L to 5L)) {
            val rejected = validateTransfer(from, to, "50000", list) as TransferValidation.Invalid
            assertThat(rejected.permissionError).isEqualTo(TransferError.SharedTransferUnsupported)
        }
    }

    private fun asset(
        id: Long,
        name: String,
        balanceVnd: Long,
        currencyCode: String = "VND",
        isShared: Boolean = false,
        sharedRole: SharedWalletRole? = null,
        remoteId: String? = null,
    ): WalletAssetItem = WalletAssetItem(
        wallet = Wallet(
            id = id,
            name = name,
            initialBalance = Money(balanceVnd * 100L),
            iconKey = Wallet.ICON_CASH,
            colorKey = Wallet.COLOR_PRIMARY,
            currencyCode = currencyCode,
            isShared = isShared,
            sharedRole = sharedRole,
            remoteId = remoteId,
        ),
        balance = Money(balanceVnd * 100L),
        monthlyIncome = Money.ZERO,
        monthlyExpense = Money.ZERO,
        transactionCount = 0,
    )
}
