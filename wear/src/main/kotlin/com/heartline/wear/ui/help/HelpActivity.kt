// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.ui.help

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.Text
import com.heartline.datalayer.DataLayerTransport
import com.heartline.wear.BuildConfig
import com.heartline.wear.R
import com.heartline.wear.di.APP_SCOPE
import com.heartline.wear.help.WatchHelpStore
import com.heartline.wear.help.WatchPosition
import com.heartline.wear.ui.theme.HeartlineWearTheme
import com.heartline.wear.ui.theme.WearColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import java.util.UUID

/** Live-only help request and countdown cancellation screen. Never enqueues SOS commands in the record outbox. */
class HelpActivity : ComponentActivity() {
    private val transport: DataLayerTransport by inject()
    private val helpStore: WatchHelpStore by inject()
    private val watchPosition: WatchPosition by inject()
    private val appScope: CoroutineScope by inject(APP_SCOPE)
    private val foregroundToken = Any()
    private val gpsState = mutableStateOf(false)
    private var activeForPause = false
    private var gpsSentForPause = false
    private var currentRequest = ""

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(STATE_REQUEST, currentRequest)
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        val nextId = intent.getStringExtra(WatchHelpStore.EXTRA_CANCEL_ID)
        if (nextId != null && nextId != currentRequest) {
            setIntent(intent)
            recreate()
        }
    }

    override fun onResume() {
        super.onResume()
        watchPosition.attach(foregroundToken)
    }

    override fun onPause() {
        val shouldNotifyStop = gpsState.value || gpsSentForPause
        if (shouldNotifyStop) {
            gpsState.value = false
            val sendStop = (activeForPause || gpsSentForPause) && currentRequest.isNotEmpty()
            gpsSentForPause = false
            if (sendStop) {
                val requestId = currentRequest
                appScope.launch {
                    try {
                        transport.sendToOne(WatchHelpStore.HELP_PATH, "gps-stop|$requestId".encodeToByteArray())
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                    }
                }
            }
        }
        watchPosition.detach(foregroundToken, currentRequest)
        super.onPause()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val storeDue = helpStore.activeDueMs()
        val storeId = helpStore.currentId()
        val storeActive = storeDue > System.currentTimeMillis() && storeId.isNotEmpty()
        val cancelTarget = intent.getStringExtra(WatchHelpStore.EXTRA_CANCEL_ID)
        val fromNotice = cancelTarget != null
        val id = cancelTarget
            ?: savedInstanceState?.getString(STATE_REQUEST)
            ?: if (storeActive) storeId else UUID.randomUUID().toString()
        currentRequest = id
        val active = storeActive && id == storeId
        activeForPause = active
        val initialDue = if (active) storeDue else 0L
        val practice = id.startsWith("practice-")
        setContent {
            HeartlineWearTheme {
                var confirm by remember { mutableStateOf(false) }
                var offerDialer by remember { mutableStateOf(false) }
                var busy by remember { mutableStateOf(helpStore.isSubmitted(id)) }
                var status by remember { mutableStateOf("") }
                var statusCode by remember { mutableStateOf("") }
                var checkingStatus by remember { mutableStateOf(false) }
                var checkBeforeCode by remember { mutableStateOf("") }
                var checkBeforeReceived by remember { mutableLongStateOf(0L) }
                var unconfirmed by remember { mutableStateOf(false) }
                var left by remember { mutableLongStateOf(initialDue - System.currentTimeMillis()) }
                var matched by remember { mutableStateOf(helpStore.currentId() == id) }
                var gps by gpsState
                val scope = rememberCoroutineScope()
                val cancellingText = stringResource(R.string.help_status_cancelling)
                val contactingText = stringResource(R.string.help_status_contacting)
                val unconfirmedText = stringResource(R.string.help_status_unconfirmed)
                val dialerUnavailableText = stringResource(R.string.help_status_dialer_unavailable)
                val countdownEndedText = stringResource(R.string.help_status_countdown_ended)
                val countdownInactiveText = stringResource(R.string.help_status_countdown_inactive)
                val gpsDeniedText = stringResource(R.string.help_watch_gps_denied)

                val grantGps = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestMultiplePermissions(),
                ) { result ->
                    gps = result[Manifest.permission.ACCESS_FINE_LOCATION] == true
                    if (gps) {
                        if (status == gpsDeniedText) status = ""
                    } else {
                        status = gpsDeniedText
                    }
                }

                DisposableEffect(gps, practice) {
                    if (BuildConfig.WATCH_GPS && gps && !practice) {
                        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    } else {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                    onDispose {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                }

                LaunchedEffect(gps, active, practice, busy, id) {
                    if (!BuildConfig.WATCH_GPS) return@LaunchedEffect
                    if (gps && !practice && !busy) watchPosition.prepare(id)
                    if (gps && active && !practice && !busy) {
                        gpsSentForPause = true
                        val sent = try {
                            transport.sendHelp("gps|$id".encodeToByteArray()) { watchPosition.arm(id, it) }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            false
                        }
                        if (!sent) {
                            gpsSentForPause = false
                            watchPosition.stop(id)
                            gps = false
                        }
                    }
                }

                fun send(action: String) {
                    if (busy && action != "status") return
                    if (action == "cancel" || action == "now") {
                        if (helpStore.currentId() != id || helpStore.activeDueMs() <= System.currentTimeMillis()) {
                            status = countdownEndedText
                            busy = true
                            return
                        }
                    }
                    busy = true
                    unconfirmed = false
                    if (action == "status") {
                        checkingStatus = true
                        checkBeforeCode = statusCode
                        checkBeforeReceived = helpStore.resultReceivedAt(id)
                    }
                    if (action == "sos" || action == "now") helpStore.markSubmitted(id)
                    status = if (action == "cancel") cancellingText else contactingText
                    scope.launch {
                        val withGps = BuildConfig.WATCH_GPS && gps && action == "sos"
                        if (withGps) gpsSentForPause = true
                        val sent = try {
                            if (withGps) {
                                val payload = "$action|$id|${System.currentTimeMillis()}|gps"
                                transport.sendHelp(payload.encodeToByteArray()) { watchPosition.arm(id, it) }
                            } else {
                                val payload = if (action == "status") {
                                    "status|$id"
                                } else {
                                    "$action|$id|${System.currentTimeMillis()}"
                                }
                                transport.sendToOne(
                                    WatchHelpStore.HELP_PATH,
                                    payload.encodeToByteArray(),
                                )
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            false
                        }
                        if (withGps && !sent) {
                            gpsSentForPause = false
                            gps = false
                            watchPosition.stop(id)
                        }
                        delay(if (sent) 7_000L else 0L)
                        if (action == "status") checkingStatus = false
                        if (!helpStore.hasResult(id)) {
                            unconfirmed = true
                            status = unconfirmedText
                            offerDialer = !practice && action != "cancel"
                        }
                    }
                }

                LaunchedEffect(id) {
                    var retries = 0
                    while (true) {
                        matched = helpStore.currentId() == id
                        left = if (matched) helpStore.activeDueMs() - System.currentTimeMillis() else 0L
                        if (!matched && (active || fromNotice) && !helpStore.hasResult(id)) {
                            status = countdownInactiveText
                            break
                        }
                        if (helpStore.hasResult(id)) {
                            val code = helpStore.resultCode(id)
                            if (!checkingStatus || code != checkBeforeCode || helpStore.resultReceivedAt(id) > checkBeforeReceived) {
                                checkingStatus = false
                                statusCode = code
                                unconfirmed = false
                                status = helpStore.statusText(code)
                                offerDialer = !practice && helpStore.shouldOfferDialer(code)
                                busy = true
                                if (helpStore.shouldStopGps(code)) {
                                    gps = false
                                    gpsSentForPause = false
                                }
                                if (helpStore.isTerminalStatus(code)) break
                            }
                        }
                        if (!practice && (busy || (active && left <= 0L)) && ++retries % 40 == 0 && retries <= 240) {
                            launch {
                                try {
                                    transport.sendToOne(
                                        WatchHelpStore.HELP_PATH,
                                        "status|$id".encodeToByteArray(),
                                    )
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                }
                            }
                        }
                        delay(250L)
                    }
                }

                val expired = (active && left <= 0L) || (fromNotice && (!active || !matched))
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    if (active && !expired) {
                        Canvas(Modifier.fillMaxSize().padding(4.dp)) {
                            drawArc(
                                color = WearColors.warn,
                                startAngle = -90f,
                                sweepAngle = 360f * (left / 60_000f).coerceIn(0f, 1f),
                                useCenter = false,
                                style = Stroke(4.dp.toPx()),
                            )
                        }
                    }
                    Column(
                        Modifier
                            .fillMaxWidth(0.82f)
                            .verticalScroll(rememberScrollState())
                            .padding(vertical = 28.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (practice) {
                            Text(stringResource(R.string.help_practice_banner), textAlign = TextAlign.Center)
                        }
                        val seconds = ((left + 999L) / 1_000L).coerceAtLeast(0L).toInt()
                        Text(
                            if (active && !expired) stringResource(R.string.help_countdown_title, seconds) else stringResource(R.string.help_label),
                            textAlign = TextAlign.Center,
                        )
                        if (busy || expired) {
                            Text(
                                status.ifEmpty { stringResource(R.string.help_status_check_phone) },
                                textAlign = TextAlign.Center,
                            )
                            if (active && left > 0L && !helpStore.hasResult(id) && unconfirmed) {
                                Button(
                                    onClick = {
                                        busy = false
                                        send("cancel")
                                    },
                                ) { Text(stringResource(R.string.help_action_retry_cancel)) }
                            }
                            if (!practice && helpStore.canCheckStatus(statusCode)) {
                                Button(onClick = { send("status") }) {
                                    Text(stringResource(R.string.help_action_check_status))
                                }
                            }
                            if (offerDialer) {
                                Button(
                                    onClick = {
                                        runCatching { startActivity(android.content.Intent(android.content.Intent.ACTION_DIAL)) }.onFailure {
                                            status = dialerUnavailableText
                                            offerDialer = false
                                        }
                                    },
                                ) { Text(stringResource(R.string.help_action_open_dialer)) }
                            }
                            Button(onClick = ::finish) { Text(stringResource(R.string.help_action_close)) }
                        } else {
                            if (active) {
                                Button(onClick = { send("cancel") }) { Text(stringResource(R.string.help_action_okay)) }
                            }
                            if (confirm) {
                                Text(stringResource(R.string.help_confirm_sms_prompt), textAlign = TextAlign.Center)
                            }
                            if (!practice) {
                                Button(
                                    onClick = {
                                        if (confirm) send(if (active) "now" else "sos") else confirm = true
                                    },
                                ) {
                                    Text(
                                        stringResource(
                                            when {
                                                confirm -> R.string.help_action_confirm
                                                active -> R.string.help_action_send_now
                                                else -> R.string.help_action_sos
                                            },
                                        ),
                                    )
                                }
                            }
                            if (status.isNotBlank() && !gps) {
                                Text(status, textAlign = TextAlign.Center)
                            }
                            if (BuildConfig.WATCH_GPS && !practice && !confirm && packageManager.hasSystemFeature(PackageManager.FEATURE_LOCATION_GPS)) {
                                Button(
                                    onClick = {
                                        if (gps) {
                                            gps = false
                                            gpsSentForPause = false
                                            watchPosition.stop(id)
                                            if (active) {
                                                scope.launch {
                                                    try {
                                                        transport.sendToOne(
                                                            WatchHelpStore.HELP_PATH,
                                                            "gps-stop|$id".encodeToByteArray(),
                                                        )
                                                    } catch (cancelled: CancellationException) {
                                                        throw cancelled
                                                    } catch (_: Exception) {
                                                    }
                                                }
                                            }
                                        } else {
                                            grantGps.launch(
                                                arrayOf(
                                                    Manifest.permission.ACCESS_COARSE_LOCATION,
                                                    Manifest.permission.ACCESS_FINE_LOCATION,
                                                ),
                                            )
                                        }
                                    },
                                ) { Text(stringResource(if (gps) R.string.help_watch_gps_on else R.string.help_watch_gps_use)) }
                                Text(stringResource(R.string.help_watch_gps_hint), textAlign = TextAlign.Center)
                            }
                            if (!active) {
                                Button(onClick = ::finish) { Text(stringResource(R.string.help_action_cancel)) }
                            }
                        }
                    }
                }
            }
        }
    }

    private companion object {
        const val STATE_REQUEST = "request"
    }
}
