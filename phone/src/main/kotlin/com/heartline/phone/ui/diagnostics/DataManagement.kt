// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.ui.diagnostics

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import com.heartline.phone.R
import com.heartline.phone.data.PrivacyManager
import com.heartline.phone.ui.components.CardRow
import com.heartline.shared.sync.EraseScope

/**
 * Privacy erasure controls backed by [PrivacyManager] via the caller's ViewModel (zero koinInject).
 */
@Composable
fun DataManagement(
    onHistory: () -> Unit,
    pending: Int = 0,
    state: PrivacyManager.State = PrivacyManager.State.IDLE,
    onRetry: () -> Unit = {},
    onReset: () -> Unit = {},
) {
    var choice by rememberSaveable { mutableStateOf<EraseScope?>(null) }
    if (state == PrivacyManager.State.BUSY) {
        CardRow(stringResource(R.string.data_removing))
        return
    }
    if (state == PrivacyManager.State.FAILED) CardRow(stringResource(R.string.data_remove_failed))
    if (state == PrivacyManager.State.CLEARED) CardRow(stringResource(R.string.data_removed_phone))
    if (pending > 0) {
        CardRow(
            stringResource(R.string.data_waiting_watch),
            subtitle = stringResource(R.string.data_waiting_watch_sub),
            onClick = onRetry,
        )
    }
    CardRow(
        stringResource(R.string.data_delete_history),
        subtitle = stringResource(R.string.data_delete_history_sub),
        onClick = { choice = EraseScope.HISTORY },
    )
    CardRow(
        stringResource(R.string.data_reset_app),
        subtitle = stringResource(R.string.data_reset_app_sub),
        onClick = { choice = EraseScope.RESET },
    )
    choice?.let { scope ->
        val reset = scope == EraseScope.RESET
        AlertDialog(
            onDismissRequest = { choice = null },
            title = { Text(stringResource(if (reset) R.string.data_reset_title else R.string.data_delete_history_title)) },
            text = {
                Text(stringResource(if (reset) R.string.data_reset_body else R.string.data_delete_history_body))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        choice = null
                        if (reset) onReset() else onHistory()
                    },
                ) { Text(stringResource(if (reset) R.string.data_reset_confirm else R.string.data_delete_history_confirm)) }
            },
            dismissButton = { TextButton(onClick = { choice = null }) { Text(stringResource(R.string.action_cancel)) } },
        )
    }
}
