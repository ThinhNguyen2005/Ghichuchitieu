package com.notepay.feature.debt

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.notepay.R
import com.notepay.domain.model.DebtRecoveryRecord

@Composable
internal fun DebtRecoveryHeader(modifier: Modifier = Modifier) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            stringResource(R.string.debt_recovery_title),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.semantics { heading() },
        )
        Text(stringResource(R.string.debt_recovery_explanation), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
internal fun DebtRecoveryRow(record: DebtRecoveryRecord, modifier: Modifier = Modifier) {
    Surface(modifier = modifier.fillMaxWidth(), tonalElevation = 1.dp, shape = MaterialTheme.shapes.medium) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(record.personName ?: stringResource(R.string.debt_recovery_unknown), style = MaterialTheme.typography.titleSmall)
            Text(stringResource(
                if (record.isSharedHistory) R.string.debt_recovery_shared_history else R.string.debt_recovery_local_history,
            ), style = MaterialTheme.typography.bodyMedium)
            Text(
                stringResource(R.string.debt_recovery_payment_count, record.recordedPaymentCount),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
