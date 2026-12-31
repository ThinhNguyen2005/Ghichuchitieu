package com.notepay.feature.transaction.form

import com.notepay.BuildConfig
import com.notepay.core.common.AppLogger

// Temporary opt-in debug-only diagnostics for the fresh offline acceptance APK.
// Never record user values, IDs, error messages, or ledger data here.
internal object TransactionSaveTrace {
    enum class Step {
        BUTTON_DISPATCHED,
        VM_ENTERED,
        SAVING_FENCE,
        SAVED_FENCE,
        CATEGORY_REJECTED,
        DIVISION_REJECTED,
        DELEGATE_NEW,
        DELEGATE_SAVING_FENCE,
        DELEGATE_CATEGORY_REJECTED,
        VALIDATION_REJECTED,
        PERSISTENCE_START,
        PERSISTENCE_SUCCESS,
        PERSISTENCE_FAILURE,
        RESULT_PUBLISHED,
    }

    fun record(step: Step) {
        if (BuildConfig.DEBUG && BuildConfig.QA_JOURNEY_SAVE_TRACE) {
            AppLogger.i("NotePaySaveTrace", step.name)
        }
    }
}
