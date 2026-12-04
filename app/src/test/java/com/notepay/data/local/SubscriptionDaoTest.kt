package com.notepay.data.local

import androidx.room.Room
import com.google.common.truth.Truth.assertThat
import com.notepay.data.local.dao.SubscriptionDao
import com.notepay.data.local.entity.SubscriptionEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class SubscriptionDaoTest {

    private lateinit var db: NotePayDatabase
    private lateinit var subscriptionDao: SubscriptionDao

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            NotePayDatabase::class.java,
        )
            .allowMainThreadQueries()
            .build()
        subscriptionDao = db.subscriptionDao()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun updateNextDueDate_updatesTargetRowOnly() = runTest {
        val id1 = subscriptionDao.upsert(
            sampleSubscription(name = "Netflix", nextDueDate = 10_000L),
        )
        val id2 = subscriptionDao.upsert(
            sampleSubscription(name = "Spotify", nextDueDate = 20_000L),
        )

        subscriptionDao.updateNextDueDate(id = id1, newDueDate = 40_000L)

        assertThat(subscriptionDao.getById(id1)?.nextDueDate).isEqualTo(40_000L)
        assertThat(subscriptionDao.getById(id2)?.nextDueDate).isEqualTo(20_000L)
    }

    @Test
    fun observeUpcoming_filtersActiveWithinLimitAndOrdersAscending() = runTest {
        subscriptionDao.upsert(sampleSubscription(name = "Due Later", nextDueDate = 3_000L, isActive = true))
        subscriptionDao.upsert(sampleSubscription(name = "Due Soon", nextDueDate = 1_000L, isActive = true))
        subscriptionDao.upsert(sampleSubscription(name = "Due Exact Limit", nextDueDate = 5_000L, isActive = true))
        subscriptionDao.upsert(sampleSubscription(name = "Beyond Limit", nextDueDate = 9_000L, isActive = true))
        subscriptionDao.upsert(sampleSubscription(name = "Inactive Soon", nextDueDate = 500L, isActive = false))

        val upcoming = subscriptionDao.observeUpcoming(limitDateMs = 5_000L).first()
        assertThat(upcoming.map { it.name })
            .containsExactly("Due Soon", "Due Later", "Due Exact Limit")
            .inOrder()

        val allActive = subscriptionDao.observeAll().first()
        assertThat(allActive.map { it.name })
            .containsExactly("Due Soon", "Due Later", "Due Exact Limit", "Beyond Limit")
            .inOrder()
    }

    @Test
    fun toggleActive_excludesInactiveFromObserveAllAndUpcomingButKeepsInStorage() = runTest {
        val id = subscriptionDao.upsert(
            sampleSubscription(name = "iCloud+", nextDueDate = 2_000L, isActive = true),
        )
        assertThat(subscriptionDao.observeAll().first()).hasSize(1)
        assertThat(subscriptionDao.observeUpcoming(limitDateMs = 5_000L).first()).hasSize(1)

        val current = checkNotNull(subscriptionDao.getById(id))
        subscriptionDao.upsert(current.copy(isActive = false))

        assertThat(subscriptionDao.observeAll().first()).isEmpty()
        assertThat(subscriptionDao.observeUpcoming(limitDateMs = 5_000L).first()).isEmpty()
        assertThat(subscriptionDao.getById(id)?.isActive).isFalse()
        assertThat(subscriptionDao.getAll()).hasSize(1)
    }

    @Test
    fun delete_removesTargetSubscriptionAndLeavesOthersIntact() = runTest {
        val id1 = subscriptionDao.upsert(sampleSubscription(name = "YouTube", nextDueDate = 1_000L))
        val id2 = subscriptionDao.upsert(sampleSubscription(name = "Gym", nextDueDate = 2_000L))

        subscriptionDao.delete(id1)

        assertThat(subscriptionDao.getById(id1)).isNull()
        assertThat(subscriptionDao.getAll().map { it.id }).containsExactly(id2)
    }

    private fun sampleSubscription(
        name: String,
        nextDueDate: Long,
        isActive: Boolean = true,
    ) = SubscriptionEntity(
        name = name,
        amountCents = 79_000_00L,
        category = "ENTERTAINMENT",
        nextDueDate = nextDueDate,
        repeatMonths = 1,
        remindDaysBefore = 3,
        note = "",
        isActive = isActive,
        createdAt = 1_000L,
    )
}
