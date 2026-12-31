package com.notepay.core.platform.widget

import android.widget.RemoteViews
import com.notepay.data.local.LedgerAuthority

/** Nonfinancial unavailable/privacy views are safe even with no ledger permit. */
internal data class FinancialWidgetViews(val views: RemoteViews, val permit: LedgerAuthority.Permit? = null)
