// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import com.heartline.datalayer.DeepLinks
import com.heartline.phone.nav.PhoneNav
import java.util.UUID

/**
 * Single-use in-process handoff from non-exported [InternalEntryActivity] to [MainActivity].
 * External apps and browsers cannot forge the nonce or populate entries here.
 */
internal object InternalLaunchBridge {
    data class Payload(val route: String?, val openAlerts: Boolean)

    private const val MAX_PENDING = 8
    private val pending = object : LinkedHashMap<String, Payload>(MAX_PENDING + 1, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Payload>?): Boolean = size > MAX_PENDING
    }

    @Synchronized
    fun put(route: String?, openAlerts: Boolean): String {
        val nonce = UUID.randomUUID().toString()
        pending[nonce] = Payload(route, openAlerts)
        return nonce
    }

    @Synchronized
    fun consume(nonce: String?): Payload? = nonce?.let { pending.remove(it) }
}

/**
 * Non-exported entry trampoline for Heartline's own widgets, Quick Settings tiles, and
 * notifications. Forwards trusted launch payloads to [MainActivity] via [InternalLaunchBridge].
 */
class InternalEntryActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0) {
            val route = DeepLinks.route(intent.data, DeepLinks.PHONE_HOST)
            val openAlerts = intent.getBooleanExtra(PhoneNav.EXTRA_OPEN_ALERTS, false)
            val nonce = InternalLaunchBridge.put(route, openAlerts)
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(PhoneNav.EXTRA_INTERNAL_NONCE, nonce)
            )
        }
        finish()
    }
}
