// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.ui.settings

import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.heartline.phone.healthconnect.HealthConnectStatus
import com.heartline.phone.healthconnect.HealthConnectSyncManager
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** Exposes optional on-device Health Connect state and actions to Settings UI without leaking data-layer types. */
class HealthConnectViewModel(
    private val manager: HealthConnectSyncManager,
) : ViewModel() {
    val status: StateFlow<HealthConnectStatus> = manager.status

    fun refresh() {
        viewModelScope.launch { manager.refreshStatus() }
    }

    fun setEnabled(on: Boolean) {
        viewModelScope.launch { manager.setEnabled(on) }
    }

    fun setImportProfile(on: Boolean) {
        viewModelScope.launch { manager.setImportProfile(on) }
    }

    fun onPermissionsResult(granted: Set<String>) {
        viewModelScope.launch { manager.onPermissionsResult(granted) }
    }

    fun syncNow() {
        viewModelScope.launch { manager.syncAll(importProfile = status.value.importProfile, forceRewrite = true) }
    }

    suspend fun requestedPermissions(forceProfileRead: Boolean = false): Set<String> =
        manager.requestedPermissions(forceProfileRead = forceProfileRead)

    fun openHealthConnectSettingsIntent(): Intent = manager.openHealthConnectSettingsIntent()

    fun openProviderStoreIntent(): Intent = manager.openProviderStoreIntent()
}
