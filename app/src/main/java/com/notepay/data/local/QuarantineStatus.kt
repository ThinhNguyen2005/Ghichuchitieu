package com.notepay.data.local

import com.notepay.data.local.dao.QuarantineSummary
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.transform

@Singleton
class QuarantineStatus @Inject constructor(
    private val database: NotePayDatabase,
    private val authority: LedgerAuthority,
) {
    @OptIn(ExperimentalCoroutinesApi::class)
    val summary: Flow<QuarantineSummary?> = authority.permit.flatMapLatest { permit ->
        if (permit==null) flowOf(null)
        else database.scopedLedgerDao().observeQuarantine().transform { value ->
            if (authority.permit.value===permit) emit(value)
        }
    }
}
