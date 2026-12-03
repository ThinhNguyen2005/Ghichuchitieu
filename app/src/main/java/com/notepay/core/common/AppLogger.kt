package com.notepay.core.common

import android.util.Log
import com.notepay.BuildConfig

/** Logs fixed, non-sensitive descriptions and keeps diagnostic details out of release logs. */
object AppLogger {
    fun i(tag: String, message: String) {
        if (BuildConfig.DEBUG) Log.i(tag, message)
    }

    fun w(tag: String, message: String) {
        if (BuildConfig.DEBUG) Log.w(tag, message)
    }

    fun e(
        tag: String,
        message: String,
        throwable: Throwable? = null,
        includeExceptionTypeOnly: Boolean = true,
    ) {
        if (!BuildConfig.DEBUG || throwable == null) {
            Log.e(tag, message)
        } else if (includeExceptionTypeOnly) {
            Log.e(tag, "$message (${throwable::class.java.simpleName})")
        } else {
            Log.e(tag, message, throwable)
        }
    }
}
