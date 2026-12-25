// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import com.heartline.datalayer.DeepLinks
import com.heartline.shared.nav.EntryLinks
import com.heartline.wear.nav.WatchRoutes
import java.util.UUID

/**
 * Single-use in-process handoff from non-exported [WatchInternalEntryActivity] to [MainActivity].
 * External apps on the watch cannot forge the nonce or populate entries here.
 */
internal object WatchInternalLaunchBridge {
    private const val MAX_PENDING = 8
    private val pending = object : LinkedHashMap<String, String>(MAX_PENDING + 1, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > MAX_PENDING
    }

    @Synchronized
    fun put(route: String): String {
        val nonce = UUID.randomUUID().toString()
        pending[nonce] = route
        return nonce
    }

    @Synchronized
    fun consume(nonce: String?): String? = nonce?.let { pending.remove(it) }
}

/**
 * Short-lived authorization list populated only by authenticated Wearable Data Layer messages
 * (`/hl/v1/open` and `/hl/v1/bp/calib-capture`) so untrusted external `heartline://watch/...`
 * `BROWSABLE` intents cannot start sensors or forge remote measurement sessions.
 */
internal object WatchOpenAuthorizer {
    internal const val TTL_MS = 90_000L
    private const val MAX_ENTRIES = 16
    internal var clockMs: () -> Long = SystemClock::elapsedRealtime

    private val allowed = object : LinkedHashMap<String, Long>(MAX_ENTRIES + 1, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean = size > MAX_ENTRIES
    }

    @Synchronized
    fun authorize(raw: String) {
        val canonical = EntryLinks.parse(raw).route
        if (canonical.isEmpty()) return
        val now = clockMs()
        pruneLocked(now)
        allowed[canonical] = now + TTL_MS
    }

    @Synchronized
    fun isAuthorized(raw: String): Boolean {
        val canonical = EntryLinks.parse(raw).route
        val now = clockMs()
        pruneLocked(now)
        val expiresAt = allowed[canonical] ?: return false
        return now <= expiresAt
    }

    @Synchronized
    fun clear() {
        allowed.clear()
    }

    private fun pruneLocked(now: Long) {
        allowed.entries.removeIf { (_, expiresAt) -> now > expiresAt }
    }
}

/**
 * Non-exported entry trampoline for Heartline's own watch tiles, complications, and notifications.
 * Forwards trusted launch routes to [MainActivity] via [WatchInternalLaunchBridge].
 */
class WatchInternalEntryActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0) {
            val route = DeepLinks.route(intent.data, DeepLinks.WATCH_HOST)
                ?: intent.getStringExtra(WatchRoutes.EXTRA_ROUTE)
            if (route != null) {
                val nonce = WatchInternalLaunchBridge.put(route)
                startActivity(
                    Intent(this, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        .putExtra(WatchRoutes.EXTRA_INTERNAL_NONCE, nonce),
                )
            }
        }
        finish()
    }
}
