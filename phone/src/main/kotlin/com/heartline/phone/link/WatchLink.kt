// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.link

import com.heartline.logging.HLog
import com.heartline.datalayer.DataLayerTransport
import com.heartline.datalayer.DeepLinks
import com.heartline.datalayer.LinkDiagnostics
import com.heartline.datalayer.RemoteOpener
import com.heartline.phone.BuildConfig
import com.heartline.phone.data.BpRepository
import com.heartline.phone.data.ProfileRepository
import com.heartline.phone.data.SettingsRepository
import com.heartline.shared.bp.BpCalibration
import com.heartline.shared.profile.UserProfile
import com.heartline.shared.sync.CalibrationStatus
import com.heartline.shared.sync.PeerProbe
import com.heartline.shared.sync.PhoneStatus
import com.heartline.shared.sync.PhoneSyncSender
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Builds the [PhoneStatus] the watch gates on, and pushes it whenever it changes. */
class PhoneStatusPublisher(
    settings: SettingsRepository,
    profiles: ProfileRepository,
    bp: BpRepository,
    private val sender: PhoneSyncSender,
    private val now: () -> Long = System::currentTimeMillis
) {
    val status: Flow<PhoneStatus> = combine(settings.onboarded, settings.termsAccepted, profiles.profile, bp.calibration) { onboarded, terms, profile, calibration ->
        build(onboarded, profile, calibration, now(), terms)
    }.distinctUntilChanged()

    suspend fun current(): PhoneStatus = status.first()

    /** Sends every change after the first value (the first one goes out in reply to the watch's hello). */
    fun start(scope: CoroutineScope) {
        scope.launch {
            status.drop(1).collect {
                // The name stays out of logs.
                HLog.i(TAG, "status changed -> ${it.describe()}")
                sender.sendStatus(it)
            }
        }
    }

    companion object {
        private const val TAG = "Heartline/Link"

        fun build(onboarded: Boolean, profile: UserProfile?, calibration: BpCalibration?, nowMs: Long, termsAccepted: Boolean) = PhoneStatus(
            appVersion = BuildConfig.VERSION_NAME,
            onboarded = onboarded,
            termsAccepted = termsAccepted,
            profileComplete = profile?.isComplete == true,
            displayName = profile?.displayName.orEmpty(),
            calcSexKnown = profile?.calcSex != null,
            calibration = when {
                calibration == null -> CalibrationStatus.MISSING
                calibration.isValid(nowMs) -> CalibrationStatus.VALID
                else -> CalibrationStatus.EXPIRED
            },
            calibrationDaysLeft = calibration?.takeIf { it.isValid(nowMs) }?.daysLeft(nowMs)
        )
    }
}

enum class OpenResult { OPENED, NOTIFIED, NO_WATCH }

/**
 * Opens a watch screen immediately via a remote activity launch. When that fails it falls back to
 * the /open message, which the watch shows as a notification that deep-links to the same screen.
 */
class WatchOpener(private val opener: RemoteOpener, private val transport: DataLayerTransport, private val sender: PhoneSyncSender) {
    suspend fun open(route: String): OpenResult {
        val notified = sender.openOnWatch(route)
        return when {
            opener.open(DeepLinks.watch(com.heartline.shared.nav.EntryLinks.stamp(route, System.currentTimeMillis()))) -> OpenResult.OPENED
            notified -> OpenResult.NOTIFIED
            else -> OpenResult.NO_WATCH
        }
    }

    val restored get() = transport.restored

    suspend fun checkReply(): Boolean = transport.testLink()

    suspend fun probe(): WatchLinkUi {
        val probe = transport.probe()
        val name = if (probe == PeerProbe.REACHABLE) transport.peerName else null
        return WatchLinkUi(probe, name, transport.diagnosticsSnapshot())
    }
}

/** What the phone can see of the watch: a connected watch running Heartline, a watch without it, or none. */
data class WatchLinkUi(
    val probe: PeerProbe,
    val name: String? = null,
    val diagnostics: LinkDiagnostics? = null,
    val noReply: Boolean = false,
)
