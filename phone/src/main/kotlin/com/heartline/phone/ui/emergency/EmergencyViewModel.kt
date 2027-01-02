// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.ui.emergency

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.heartline.phone.emergency.EmergencyCenter
import com.heartline.phone.emergency.EmergencyEpisode
import com.heartline.phone.emergency.EmergencyLocationStatus
import com.heartline.phone.emergency.EmergencyReadiness
import com.heartline.phone.emergency.EmergencyReceipt
import com.heartline.phone.emergency.Point
import com.heartline.phone.emergency.Protection
import com.heartline.phone.emergency.Trigger
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Shared UI state bridge between EmergencyCenter and Compose screens without KoinPlatform leaks. */
class EmergencyViewModel(
    private val center: EmergencyCenter,
) : ViewModel() {
    val history: Flow<List<EmergencyEpisode>> = center.history
    val receipts: Flow<List<EmergencyReceipt>> = center.receipts
    val shortcut: StateFlow<Boolean> = center.shortcut.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)
    val practice: StateFlow<EmergencyCenter.Practice?> = center.practice
    val locationStatus: StateFlow<EmergencyLocationStatus?> = center.locationStatus

    private val readinessState = MutableStateFlow(EmergencyReadiness.NOT_SET_UP)
    val readiness: StateFlow<EmergencyReadiness> = readinessState.asStateFlow()

    private val configState = MutableStateFlow<Protection?>(null)
    val config: StateFlow<Protection?> = configState.asStateFlow()

    private val loadFailedState = MutableStateFlow(false)
    val loadFailed: StateFlow<Boolean> = loadFailedState.asStateFlow()

    fun setReviewing(reviewing: Boolean) = center.setOverlayReviewing(reviewing)

    private suspend fun safeReadiness(p: Protection, setup: Boolean = false): EmergencyReadiness = try {
        center.readiness(p, setup)
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        EmergencyReadiness.REVIEW_SETTINGS
    }

    fun refresh(setup: Boolean = false) {
        viewModelScope.launch {
            runCatching { center.config() }
                .onSuccess { p ->
                    configState.value = p
                    loadFailedState.value = false
                    readinessState.value = safeReadiness(p, setup)
                }
                .onFailure {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    configState.value = null
                    loadFailedState.value = true
                    readinessState.value = EmergencyReadiness.REVIEW_SETTINGS
                }
        }
    }

    suspend fun loadConfig(): Protection = try {
        center.config().also {
            configState.value = it
            loadFailedState.value = false
            readinessState.value = safeReadiness(it)
        }
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        configState.value = null
        loadFailedState.value = true
        throw error
    }

    suspend fun computeReadiness(p: Protection, setup: Boolean = false): EmergencyReadiness =
        center.readiness(p, setup).also { readinessState.value = it }

    suspend fun save(next: Protection): Protection = center.save(next).also {
        configState.value = it
        loadFailedState.value = false
        readinessState.value = safeReadiness(it)
    }

    suspend fun verifyEpisodeCurrent(episode: EmergencyEpisode): Boolean =
        center.config().revision == episode.revision && center.event(episode.id) == episode

    fun setShortcut(show: Boolean) {
        viewModelScope.launch { center.setShortcut(show) }
    }

    fun rehearse() = center.rehearse()

    fun finishPractice(id: String? = null) = center.finishPractice(id)

    suspend fun cancel(id: String) = center.cancel(id)

    suspend fun expire(id: String, early: Boolean = false) = center.expire(id, early)

    suspend fun event(id: String): EmergencyEpisode? = center.event(id)

    suspend fun acquireLocation(): Point? = center.locate()

    suspend fun trackLocation(durationMs: Long, onPoint: (Point) -> Unit) =
        center.gps.track(durationMs, foreground = false, onPoint = onPoint)

    suspend fun manual(
        p: Protection,
        signal: Trigger,
        recipients: Set<String>,
        point: Point?,
        id: String = java.util.UUID.randomUUID().toString(),
        immediate: Boolean = false,
    ): String = center.manual(p, signal, recipients, point, id = id, immediate = immediate)

    suspend fun previewText(
        episode: EmergencyEpisode,
        p: Protection,
        contact: com.heartline.phone.emergency.Contact,
        point: Point?,
        automatic: Boolean = false,
    ): String = center.text(episode, p, contact, point, automatic = automatic)
}
