// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.sync

import com.google.android.gms.wearable.CapabilityInfo
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService
import com.heartline.datalayer.DataLayerTransport
import com.heartline.logging.HLog
import com.heartline.phone.di.APP_SCOPE
import com.heartline.shared.diag.RemoteLogs
import com.heartline.shared.sync.Envelope
import com.heartline.shared.sync.PhoneSyncEngine
import com.heartline.shared.sync.Protocol
import com.heartline.shared.sync.SyncMessageQueue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject

/** Receives records from the watch even when the phone UI isn't running. */
class PhoneSyncService : WearableListenerService() {
    private val engine: PhoneSyncEngine by inject()
    private val transport: DataLayerTransport by inject()
    private val remoteLogs: RemoteLogs by inject()
    private val inbox: WatchLogInbox by inject()
    private val messageQueue: SyncMessageQueue by inject()
    private val emergency: com.heartline.phone.emergency.EmergencyCenter by inject()
    // App-wide scope: a save must not be cancelled when this short-lived service is destroyed.
    private val scope: CoroutineScope by inject(APP_SCOPE)

    override fun onMessageReceived(event: MessageEvent) {
        if (event.path == com.heartline.phone.emergency.EmergencyCenter.WATCH_GPS_PATH) {
            transport.noteInbound()
            if (event.data.size <= 256) {
                emergency.acceptWatchPoint(event.sourceNodeId, event.data.decodeToString())
            }
            return
        }
        if (event.path == com.heartline.phone.emergency.EmergencyCenter.HELP_PATH) {
            transport.noteInbound()
            if (event.data.size > 512) return
            val command = event.data.decodeToString()
            val peer = event.sourceNodeId
            val wake = runCatching {
                getSystemService(android.os.PowerManager::class.java)
                    ?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "Heartline:WatchHelp")
                    ?.apply { acquire(15_000L) }
            }.getOrNull()
            scope.launch {
                try {
                    runCatching { emergency.command(command, peer) }
                        .onFailure { e ->
                            if (e is CancellationException) throw e
                            HLog.w("Heartline/Help", "watch help command failed", e)
                        }
                } finally {
                    runCatching { if (wake?.isHeld == true) wake.release() }
                }
            }
            return
        }
        val envelope = Envelope(event.path, event.data)
        if (event.path == Protocol.LINK_PONG) {
            scope.launch {
                runCatching { transport.deliver(envelope) }
                    .onFailure { e ->
                        if (e is CancellationException) throw e
                        HLog.w("Heartline/Sync", "link pong failed", e)
                    }
            }
            return
        }
        val handleTask: suspend () -> Unit = {
            runCatching {
                transport.deliver(envelope)
                engine.handle(envelope)
            }.onFailure { e ->
                if (e is CancellationException) throw e
                HLog.w("Heartline/Sync", "message ${event.path} failed", e)
            }
        }
        if (
            event.path == Protocol.MEASURE_STATE ||
            event.path == Protocol.MEASURE_CANCEL ||
            event.path == Protocol.ALERT_RECEIPT ||
            event.path == Protocol.ERASE_ACK
        ) {
            scope.launch { handleTask() }
        } else {
            messageQueue.submit(handleTask)
        }
    }

    override fun onCapabilityChanged(capabilityInfo: CapabilityInfo) {
        if (capabilityInfo.name != Protocol.CAPABILITY_WATCH || capabilityInfo.nodes.isEmpty()) return
        HLog.i("Heartline/Sync", "capability '${capabilityInfo.name}' reachable: ${capabilityInfo.nodes.joinToString { it.id }}")
        transport.onPeerReachable()
    }

    override fun onChannelOpened(channel: ChannelClient.Channel) {
        scope.launch {
            runCatching {
                if (channel.path.startsWith(Protocol.LOGS_SEGMENT_PREFIX)) {
                    // A segment of the watch's log: streamed into a file, not read into memory.
                    val requestId = channel.path.removePrefix(Protocol.LOGS_SEGMENT_PREFIX)
                    transport.readChannelStream(channel) { remoteLogs.onSegment(requestId, it) }
                } else if (channel.path.startsWith(Protocol.LOGS_ARCHIVE_PREFIX)) {
                    // A finished log segment or raw session the watch moves here: into the archive, then acked.
                    val (type, name) = channel.path.removePrefix(Protocol.LOGS_ARCHIVE_PREFIX).split('/', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
                    transport.readChannelStream(channel) { inbox.receive(type, name, it) }
                } else {
                    engine.handle(Envelope(channel.path, transport.readChannel(channel)))
                }
            }.onFailure { e ->
                if (e is CancellationException) throw e
                HLog.w("Heartline/Sync", "channel ${channel.path} failed", e)
            }
        }
    }
}
