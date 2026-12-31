package com.notepay.data

import com.google.common.truth.Truth.assertThat
import com.notepay.data.local.NotePayDatabase
import com.notepay.data.local.ScopedTransactionAccess
import com.notepay.data.local.dao.TransactionDao
import com.notepay.data.local.entity.TransactionEntity
import com.notepay.data.local.model.WalletStatsProjection
import com.notepay.data.mapper.TransactionMapper
import com.notepay.data.repository.CategoryRepositoryImpl
import com.notepay.data.repository.TransactionRepositoryImpl
import com.notepay.domain.model.Category
import com.notepay.MainDispatcherRule
import io.mockk.mockk
import io.mockk.every
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class TransactionRepositoryImplTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule(UnconfinedTestDispatcher())

    private lateinit var categoryRepository: CategoryRepositoryImpl
    private lateinit var transactionRepository: TransactionRepositoryImpl
    private lateinit var fakeDao: FakeTransactionDao

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        
        // Reset SharedPreferences
        val prefs = context.getSharedPreferences("notepay_custom_categories", android.content.Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        
        Category.registerCustomCategories(emptyList())

        categoryRepository = CategoryRepositoryImpl(context)
        fakeDao = FakeTransactionDao()
        transactionRepository = TransactionRepositoryImpl(
            dao = mockk<ScopedTransactionAccess> {
                every { observeAll() } answers { fakeDao.observeAll() }
                every { observeById(any()) } answers { fakeDao.observeById(firstArg()) }
            },
            mapper = TransactionMapper(),
            categoryRepository = categoryRepository,
            database = mockk<NotePayDatabase>(relaxed = true),
            context = context,
            dispatcher = mainDispatcherRule.testDispatcher
        )
    }

    @Test
    fun testCategoryRenameUpdatesTransactionFlow() = runTest {
        // 1. Add custom category
        val customCat = Category(
            id = "CUSTOM_1",
            displayName = "Di chuyển cũ",
            colorArgb = 0xFF64B5F6L,
            isIncome = false,
            isCustom = true
        )
        categoryRepository.addCustomCategory(customCat)

        // 2. Set transaction in fake DAO
        val tx = TransactionEntity(
            id = 10L,
            amountCents = 10000L,
            type = "EXPENSE",
            category = "CUSTOM_1",
            note = "Xe om",
            occurredAt = 1000L,
            walletId = 1L,
            createdAt = 1000L
        )
        fakeDao.emit(listOf(tx))

        // 3. Collect transaction flow
        val emittedList = mutableListOf<List<com.notepay.domain.model.Transaction>>()
        val collectJob = launch(mainDispatcherRule.testDispatcher) {
            transactionRepository.observeAll().collect {
                emittedList.add(it)
            }
        }

        // Verify initial state
        assertThat(emittedList).isNotEmpty()
        assertThat(emittedList.last()).hasSize(1)
        assertThat(emittedList.last()[0].category.displayName).isEqualTo("Di chuyển cũ")

        // 4. Edit custom category (rename to "Di chuyển mới")
        val updatedCat = customCat.copy(displayName = "Di chuyển mới")
        categoryRepository.addCustomCategory(updatedCat)

        // Verify the flow emitted a new list and it has the updated display name!
        assertThat(emittedList).hasSize(2)
        assertThat(emittedList.last()[0].category.displayName).isEqualTo("Di chuyển mới")

        collectJob.cancel()
    }

    @Test
    fun observeByIdMapsTheLatestTransaction() = runTest {
        val tx = TransactionEntity(
            id = 11L,
            amountCents = 25000L,
            type = "EXPENSE",
            category = Category.FOOD.id,
            note = "An trua",
            occurredAt = 1000L,
            walletId = 1L,
            createdAt = 1000L,
        )
        fakeDao.emit(listOf(tx))

        val observed = transactionRepository.observeById(tx.id).first()

        assertThat(observed?.id).isEqualTo(tx.id)
        assertThat(observed?.amount?.amountInCents).isEqualTo(tx.amountCents)
    }

    private class FakeTransactionDao : TransactionDao {
        private val flow = MutableStateFlow<List<TransactionEntity>>(emptyList())

        fun emit(list: List<TransactionEntity>) {
            flow.value = list
        }

        override fun observeAll(): Flow<List<TransactionEntity>> = flow
        override suspend fun getAll(): List<TransactionEntity> = flow.value
        override suspend fun hasUnresolvedForRestore(): Boolean =
            flow.value.any { it.syncStatus !in setOf("LOCAL_ONLY", "SYNCED") }
        override suspend fun deleteAll() {
            flow.value = emptyList()
        }
        override fun observeByRange(startMillis: Long, endMillis: Long): Flow<List<TransactionEntity>> = flow
        override fun observeAllOccurredDates(): Flow<List<Long>> = flow.map { list -> list.map { it.occurredAt } }
        override fun observeRecentNonTransfers(sinceMillis: Long): Flow<List<TransactionEntity>> = flow.map { list -> list.filter { it.occurredAt >= sinceMillis } }
        override fun observeByWallet(walletId: Long): Flow<List<TransactionEntity>> = flow
        override fun observeByWalletAndRange(walletId: Long, startMillis: Long, endMillis: Long): Flow<List<TransactionEntity>> =
            flow.map { entities -> entities.filter { it.walletId == walletId && it.occurredAt in startMillis..endMillis } }
        override fun observeWalletStats(
            monthStartMillis: Long,
            monthEndMillis: Long,
        ): Flow<List<WalletStatsProjection>> = flow.map { emptyList() }
        override suspend fun getById(id: Long): TransactionEntity? = flow.value.find { it.id == id }
        override suspend fun getByRemoteId(remoteId: String): TransactionEntity? =
            flow.value.find { it.remoteId == remoteId }
        override suspend fun getByOperationId(operationId: String): TransactionEntity? =
            flow.value.find { it.operationId == operationId }
        override suspend fun markSyncFailed(id: Long, operationId: String, updatedAt: Long) = Unit
        override suspend fun markSyncSynced(
            id: Long,
            operationId: String,
            expectedUpdatedAt: Long,
            expectedDeletedAt: Long?,
            remoteId: String?,
            createdByUserId: String?,
            createdByName: String?,
            remoteUpdatedAt: Long,
        ) = Unit
        override suspend fun markSoftDeleted(
            id: Long,
            deletedAtEpochMs: Long,
            updatedAtEpochMs: Long,
            syncStatus: String,
        ) = Unit
        override suspend fun getByTransferGroupId(groupId: String): List<TransactionEntity> =
            flow.value.filter { it.transferGroupId == groupId }
        override suspend fun hasInternalTransfer(walletId: Long): Boolean =
            flow.value.any { it.walletId == walletId && it.isInternalTransfer }
        override fun observeById(id: Long): Flow<TransactionEntity?> =
            flow.map { entities -> entities.find { it.id == id } }
        override suspend fun upsert(entity: TransactionEntity): Long = 0L
        override suspend fun delete(id: Long) = Unit
        override suspend fun deleteTransferGroup(groupId: String) = Unit

        override suspend fun findRecentSimilar(
            noteKeyword: String,
            startMillis: Long,
            endMillis: Long
        ): List<TransactionEntity> {
            return flow.value.filter { entity ->
                entity.note.contains(noteKeyword, ignoreCase = true) &&
                        entity.occurredAt in startMillis..endMillis
            }
        }
    }
}
