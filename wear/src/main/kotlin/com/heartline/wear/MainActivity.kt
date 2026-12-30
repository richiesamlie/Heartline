// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import com.heartline.datalayer.DeepLinks
import com.heartline.logging.HLog
import com.heartline.wear.data.WatchRecordStore
import com.heartline.wear.di.APP_SCOPE
import com.heartline.wear.link.AppForeground
import com.heartline.wear.link.WatchCommandBus
import com.heartline.wear.monitor.WatchNotifier
import com.heartline.wear.nav.WatchRoutes
import com.heartline.wear.sensor.SensorGateway
import com.heartline.wear.sync.SyncWorker
import com.heartline.wear.ui.HeartlineWearApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import org.koin.core.Koin
import org.koin.core.context.GlobalContext

class MainActivity : ComponentActivity() {
    private val bus: WatchCommandBus by inject()

    /** The last route this activity queued, kept across recreation so an old intent never opens twice. */
    private var handledRoute: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Also when the activity is recreated (the system had stopped the app): the phone's
        // request may be the very intent that brought it back.
        handledRoute = savedInstanceState?.getString(KEY_HANDLED)
        HLog.i(TAG, "created (restored=${savedInstanceState != null})")
        handle(intent, restored = savedInstanceState != null)
        setContent { HeartlineWearApp() }
    }

    /** singleTop: the phone (or a notification) opening a screen while the app is already running. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        HLog.i(TAG, "new intent")
        handle(intent, restored = false)
    }

    /**
     * Queues the screen [intent] asks for. A [restored] activity sees the intent that first
     * launched it again: that one was already opened and is skipped.
     */
    private fun handle(intent: Intent?, restored: Boolean) {
        if (intent == null || (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return
        val route = routeOf(intent) ?: return
        if (restored && route == handledRoute) {
            HLog.i(TAG, "already opened: $route")
            return
        }
        handledRoute = route
        HLog.i(TAG, "open request: $route")
        bus.post(route)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_HANDLED, handledRoute)
    }

    override fun onResume() {
        super.onResume()
        AppForeground.resumed = true
        WatchNotifier.cancelOpenRequest(this)
        val koin = GlobalContext.getOrNull()
        koin?.getOrNull<SensorGateway>()?.onForegroundChanged(true)
        flushPendingSyncOnForeground(koin)
    }

    private fun flushPendingSyncOnForeground(koin: Koin?) {
        val store = koin?.getOrNull<WatchRecordStore>() ?: return
        val scope = koin.getOrNull<CoroutineScope>(APP_SCOPE) ?: return
        val app = applicationContext
        scope.launch(Dispatchers.IO) {
            try {
                if (SyncWorker.hasPendingOutbox(store)) {
                    SyncWorker.enqueue(app, replace = false)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                HLog.w(TAG, "foreground sync flush failed", e)
            }
        }
    }

    override fun onPause() {
        AppForeground.resumed = false
        GlobalContext.getOrNull()?.getOrNull<SensorGateway>()?.onForegroundChanged(false)
        super.onPause()
    }

    private fun routeOf(intent: Intent?): String? {
        val trusted = WatchInternalLaunchBridge.consume(intent?.getStringExtra(WatchRoutes.EXTRA_INTERNAL_NONCE))
        if (trusted != null) {
            val canonical = com.heartline.shared.nav.EntryLinks.parse(trusted).route
            return trusted.takeIf { WatchRoutes.isExternal(canonical) }
        }
        val raw = DeepLinks.route(intent?.data, DeepLinks.WATCH_HOST) ?: return null
        val canonical = com.heartline.shared.nav.EntryLinks.parse(raw).route
        if (WatchRoutes.isPassiveExternal(canonical) || (WatchRoutes.isExternal(canonical) && WatchOpenAuthorizer.isAuthorized(raw))) {
            return raw
        }
        HLog.w(TAG, "rejected unauthorized external route: $canonical")
        return null
    }

    companion object {
        const val EXTRA_ROUTE = WatchRoutes.EXTRA_ROUTE
        private const val KEY_HANDLED = "handled_route"
        private const val TAG = "Heartline/Open"
        const val ROUTE_BP = WatchRoutes.BLOOD_PRESSURE
        const val ROUTE_BP_CALIBRATION = WatchRoutes.BP_CALIBRATION
        const val ROUTE_ECG = WatchRoutes.ECG
        const val ROUTE_HEART_RATE = WatchRoutes.HEART_RATE
        const val ROUTE_SETUP = WatchRoutes.SETUP
        const val ROUTE_BREATHE = WatchRoutes.BREATHE
        const val ROUTE_UPDATES = WatchRoutes.UPDATES
    }
}
