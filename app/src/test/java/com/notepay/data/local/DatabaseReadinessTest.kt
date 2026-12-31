package com.notepay.data.local

import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test

class DatabaseReadinessTest {
    @Test
    fun concurrentEntryPointsShareProbeAndBlockedStateRequiresExplicitRetry() = runTest {
        val db = mockk<NotePayDatabase>()
        val helper = mockk<SupportSQLiteOpenHelper>()
        val opened = mockk<SupportSQLiteDatabase>()
        every { db.openHelper } returns helper
        every { helper.writableDatabase } throws IllegalStateException("migration conflict")
        val readiness = DatabaseReadiness(db, StandardTestDispatcher(testScheduler), LedgerAuthority(db, StandardTestDispatcher(testScheduler)))
        val worker = async { readiness.ensureReady() }
        val widget = async { readiness.ensureReady() }
        assertThat(worker.await()).isFalse()
        assertThat(widget.await()).isFalse()
        verify(exactly = 1) { helper.writableDatabase }

        every { helper.writableDatabase } returns opened
        assertThat(readiness.ensureReady()).isFalse()
        verify(exactly = 1) { helper.writableDatabase }
        assertThat(readiness.ensureReady(retry = true)).isTrue()
        assertThat(readiness.ensureReady()).isTrue()
        verify(exactly = 2) { helper.writableDatabase }
    }
}
