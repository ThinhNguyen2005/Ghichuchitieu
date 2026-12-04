package com.notepay.domain.usecase

import com.google.common.truth.Truth.assertThat
import com.notepay.domain.model.Category
import com.notepay.domain.model.SharedWalletRole
import com.notepay.domain.model.SyncStatus
import com.notepay.domain.model.Transaction
import com.notepay.domain.model.TransactionType
import com.notepay.domain.model.Wallet
import com.notepay.domain.money.Money
import com.notepay.domain.repository.TransactionRepository
import com.notepay.domain.repository.WalletRepository
import com.notepay.domain.shared.SharedTransactionSyncPort
import com.notepay.domain.shared.SharedWalletPermissionDeniedException
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.math.BigDecimal
import kotlin.test.assertFailsWith
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class TransferBetweenWalletsUseCaseTest {

    private val transactionRepository = mockk<TransactionRepository>()
    private val walletRepository = mockk<WalletRepository>()
    private val sharedSyncPort = mockk<SharedTransactionSyncPort>()
    private val dispatcher = StandardTestDispatcher()
    private val useCase = TransferBetweenWalletsUseCase(transactionRepository, dispatcher)
    private val fullUseCase = TransferBetweenWalletsUseCase(
        transactionRepository = transactionRepository,
        walletRepository = walletRepository,
        sharedTransactionSyncPort = sharedSyncPort,
        ioDispatcher = dispatcher,
    )
    private val occurredAt = Instant.fromEpochMilliseconds(1_700_000_000_000L)

    @Test
    fun `writes an internal expense and income pair for the selected wallets`() = runTest(dispatcher) {
        val outgoingSlot = slot<Transaction>()
        val incomingSlot = slot<Transaction>()
        coEvery {
            transactionRepository.upsertTransferPair(capture(outgoingSlot), capture(incomingSlot))
        } returns (101L to 102L)

        val result = useCase(
            fromWalletId = 1L,
            toWalletId = 2L,
            amount = Money(500_000_00L),
            outgoingNote = "Chuyển đến MoMo",
            incomingNote = "Nhận từ TPBank",
            occurredAt = occurredAt,
        )

        assertThat(result.isSuccess).isTrue()

        val outgoing = outgoingSlot.captured
        assertThat(outgoing.type).isEqualTo(TransactionType.EXPENSE)
        assertThat(outgoing.category).isEqualTo(Category.OTHER)
        assertThat(outgoing.walletId).isEqualTo(1L)
        assertThat(outgoing.amount).isEqualTo(Money(500_000_00L))
        assertThat(outgoing.note).isEqualTo("Chuyển đến MoMo")
        assertThat(outgoing.isInternalTransfer).isTrue()
        assertThat(outgoing.occurredAt).isEqualTo(occurredAt)

        val incoming = incomingSlot.captured
        assertThat(incoming.type).isEqualTo(TransactionType.INCOME)
        assertThat(incoming.category).isEqualTo(Category.OTHER)
        assertThat(incoming.walletId).isEqualTo(2L)
        assertThat(incoming.amount).isEqualTo(Money(500_000_00L))
        assertThat(incoming.note).isEqualTo("Nhận từ TPBank")
        assertThat(incoming.isInternalTransfer).isTrue()
        assertThat(incoming.occurredAt).isEqualTo(occurredAt)
        assertThat(outgoing.transferGroupId).isNotEmpty()
        assertThat(incoming.transferGroupId).isEqualTo(outgoing.transferGroupId)
    }

    @Test
    fun `rejects a transfer into the same wallet without writing anything`() = runTest(dispatcher) {
        val result = useCase(
            fromWalletId = 3L,
            toWalletId = 3L,
            amount = Money(100_000_00L),
            outgoingNote = "out",
            incomingNote = "in",
            occurredAt = occurredAt,
        )

        assertThat(result.isFailure).isTrue()
        assertThat(result.exceptionOrNull()).isInstanceOf(IllegalArgumentException::class.java)
        coVerify(exactly = 0) { transactionRepository.upsertTransferPair(any(), any()) }
    }

    @Test
    fun `rejects a non positive amount without writing anything`() = runTest(dispatcher) {
        val result = useCase(
            fromWalletId = 1L,
            toWalletId = 2L,
            amount = Money(0L),
            outgoingNote = "out",
            incomingNote = "in",
            occurredAt = occurredAt,
        )

        assertThat(result.isFailure).isTrue()
        coVerify(exactly = 0) { transactionRepository.upsertTransferPair(any(), any()) }
    }

    @Test
    fun `preserves CancellationException`() = runTest(dispatcher) {
        coEvery {
            transactionRepository.upsertTransferPair(any(), any())
        } throws CancellationException("cancelled")

        assertFailsWith<CancellationException> {
            useCase(
                fromWalletId = 1L,
                toWalletId = 2L,
                amount = Money(100_000_00L),
                outgoingNote = "out",
                incomingNote = "in",
                occurredAt = occurredAt,
            )
        }
    }

    @Test
    fun `converts cross-currency transfer using live FX rates`() = runTest(dispatcher) {
        val usdWallet = sampleWallet(id = 1L, currencyCode = "USD")
        val vndWallet = sampleWallet(id = 2L, currencyCode = "VND")
        val outgoingSlot = slot<Transaction>()
        val incomingSlot = slot<Transaction>()
        coEvery { walletRepository.getById(1L) } returns usdWallet
        coEvery { walletRepository.getById(2L) } returns vndWallet
        every { sharedSyncPort.prepareTransactionForUpsert(any(), any(), isNull(), any()) } answers { secondArg() }
        coEvery {
            transactionRepository.upsertTransferPair(capture(outgoingSlot), capture(incomingSlot))
        } returns (10L to 11L)

        val result = fullUseCase(
            fromWalletId = 1L,
            toWalletId = 2L,
            amount = Money(1_000L), // $10.00
            outgoingNote = "USD -> VND",
            incomingNote = "VND <- USD",
            occurredAt = occurredAt,
            rates = mapOf("USD" to BigDecimal("0.00004")),
        )

        assertThat(result.isSuccess).isTrue()
        assertThat(outgoingSlot.captured.amount).isEqualTo(Money(1_000L))
        assertThat(incomingSlot.captured.amount).isEqualTo(Money(25_000_000L))
        assertThat(outgoingSlot.captured.transferGroupId).isEqualTo(incomingSlot.captured.transferGroupId)
    }

    @Test
    fun `blocks cross-currency transfer when valid exchange rate is missing`() = runTest(dispatcher) {
        coEvery { walletRepository.getById(1L) } returns sampleWallet(id = 1L, currencyCode = "USD")
        coEvery { walletRepository.getById(2L) } returns sampleWallet(id = 2L, currencyCode = "VND")

        val result = fullUseCase(
            fromWalletId = 1L,
            toWalletId = 2L,
            amount = Money(1_000L),
            outgoingNote = "out",
            incomingNote = "in",
            occurredAt = occurredAt,
            rates = null,
        )

        assertThat(result.isFailure).isTrue()
        assertThat(result.exceptionOrNull()).isInstanceOf(IllegalArgumentException::class.java)
        coVerify(exactly = 0) { transactionRepository.upsertTransferPair(any(), any()) }
    }

    @Test
    fun `blocks transfer when source or destination shared wallet role is VIEWER`() = runTest(dispatcher) {
        val viewerWallet = sampleWallet(
            id = 1L,
            isShared = true,
            remoteId = "remote-1",
            sharedRole = SharedWalletRole.VIEWER,
        )
        val personalWallet = sampleWallet(id = 2L)

        coEvery { walletRepository.getById(1L) } returns viewerWallet
        coEvery { walletRepository.getById(2L) } returns personalWallet

        val fromViewerResult = fullUseCase(
            fromWalletId = 1L,
            toWalletId = 2L,
            amount = Money(10_000L),
            outgoingNote = "out",
            incomingNote = "in",
            occurredAt = occurredAt,
        )
        assertThat(fromViewerResult.isFailure).isTrue()
        assertThat(fromViewerResult.exceptionOrNull()).isInstanceOf(SharedWalletPermissionDeniedException::class.java)

        val toViewerResult = fullUseCase(
            fromWalletId = 2L,
            toWalletId = 1L,
            amount = Money(10_000L),
            outgoingNote = "out",
            incomingNote = "in",
            occurredAt = occurredAt,
        )
        assertThat(toViewerResult.isFailure).isTrue()
        assertThat(toViewerResult.exceptionOrNull()).isInstanceOf(SharedWalletPermissionDeniedException::class.java)
        coVerify(exactly = 0) { transactionRepository.upsertTransferPair(any(), any()) }
    }

    @Test
    fun `prepares and saves shared transfer pair via SharedTransactionSyncPort`() = runTest(dispatcher) {
        val sharedFrom = sampleWallet(
            id = 1L,
            isShared = true,
            remoteId = "remote-shared-1",
            sharedRole = SharedWalletRole.EDITOR,
        )
        val personalTo = sampleWallet(id = 2L)
        val outgoingSlot = slot<Transaction>()
        val incomingSlot = slot<Transaction>()
        coEvery { walletRepository.getById(1L) } returns sharedFrom
        coEvery { walletRepository.getById(2L) } returns personalTo
        every { sharedSyncPort.prepareTransactionForUpsert(sharedFrom, any(), isNull(), any()) } answers {
            secondArg<Transaction>().copy(operationId = "op-shared-out", syncStatus = SyncStatus.PENDING)
        }
        every { sharedSyncPort.prepareTransactionForUpsert(personalTo, any(), isNull(), any()) } answers {
            secondArg()
        }
        coEvery {
            sharedSyncPort.saveSharedTransferPair(sharedFrom, personalTo, any())
        } coAnswers {
            thirdArg<suspend () -> Pair<Long, Long>>().invoke()
        }
        coEvery {
            transactionRepository.upsertTransferPair(capture(outgoingSlot), capture(incomingSlot))
        } returns (51L to 52L)

        val result = fullUseCase(
            fromWalletId = 1L,
            toWalletId = 2L,
            amount = Money(50_000_00L),
            outgoingNote = "out",
            incomingNote = "in",
            occurredAt = occurredAt,
        )

        assertThat(result.isSuccess).isTrue()
        verify(exactly = 1) { sharedSyncPort.prepareTransactionForUpsert(sharedFrom, any(), isNull(), any()) }
        verify(exactly = 1) { sharedSyncPort.prepareTransactionForUpsert(personalTo, any(), isNull(), any()) }
        coVerify(exactly = 1) { sharedSyncPort.saveSharedTransferPair(sharedFrom, personalTo, any()) }
        assertThat(outgoingSlot.captured.operationId).isEqualTo("op-shared-out")
        assertThat(outgoingSlot.captured.syncStatus).isEqualTo(SyncStatus.PENDING)
    }

    private fun sampleWallet(
        id: Long,
        currencyCode: String = "VND",
        isShared: Boolean = false,
        remoteId: String? = null,
        sharedRole: SharedWalletRole? = null,
    ) = Wallet(
        id = id,
        name = "Wallet $id",
        initialBalance = Money.ZERO,
        iconKey = "cash",
        colorKey = "primary",
        currencyCode = currencyCode,
        isShared = isShared,
        remoteId = remoteId,
        sharedRole = sharedRole,
    )
}
