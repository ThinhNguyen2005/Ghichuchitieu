package com.notepay.core.navigation

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.notepay.R
import com.notepay.data.local.dao.QuarantineSummary

@Composable
internal fun QuarantineNotice(summary: QuarantineSummary, onRecovery: () -> Unit) {
    if (summary.total==0L) return
    var details by remember { mutableStateOf(false) }
    Surface(
        modifier=Modifier.fillMaxWidth().semantics { liveRegion=LiveRegionMode.Polite },
        color=MaterialTheme.colorScheme.tertiaryContainer,
        contentColor=MaterialTheme.colorScheme.onTertiaryContainer,
    ) {
        Column(Modifier.padding(horizontal=16.dp,vertical=8.dp)) {
            Text(stringResource(R.string.ledger_quarantine_heading,summary.total),style=MaterialTheme.typography.titleSmall)
            Text(stringResource(R.string.ledger_quarantine_excluded))
            TextButton(onClick={ details=true }) { Text(stringResource(R.string.ledger_quarantine_details)) }
        }
    }
    if (details) AlertDialog(
        onDismissRequest={ details=false },
        title={ Text(stringResource(R.string.ledger_quarantine_details)) },
        text={ Column {
            Text(stringResource(R.string.ledger_quarantine_counts,
                summary.wallets,summary.transactions,summary.splits,summary.debts,summary.payments,summary.queuedChanges))
            Text(stringResource(R.string.ledger_quarantine_recovery))
        } },
        confirmButton={ TextButton(onClick={ details=false; onRecovery() }) { Text(stringResource(R.string.ledger_quarantine_open_backup)) } },
    )
}
