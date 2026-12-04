// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.datalayer

import com.heartline.logging.HLog
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.wear.remote.interactions.RemoteActivityHelper
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executors
import kotlin.coroutines.resume

/**
 * Opens a Heartline screen on the other device right away (no notification to tap), via a
 * `heartline://` deep link the other app's MainActivity handles.
 */
class RemoteOpener(
    context: Context,
    private val transport: DataLayerTransport,
    private val timeoutMs: Long = OPEN_TIMEOUT_MS,
) {
    private val helper = RemoteActivityHelper(
        context.applicationContext,
        Executors.newCachedThreadPool { Thread(it, "RemoteOpener").apply { isDaemon = true } },
    )

    internal var startOverride: ((Intent, String) -> ListenableFuture<Void>)? = null

    /** @return true when the other device accepted the launch within [timeoutMs]. */
    suspend fun open(uri: String, nodeId: String? = null): Boolean {
        val node = nodeId ?: transport.peerNodeId() ?: return false.also { HLog.w(TAG, "open $uri: no peer") }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri)).addCategory(Intent.CATEGORY_BROWSABLE)
        val result = withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val future = runCatching {
                    startOverride?.invoke(intent, node) ?: helper.startRemoteActivity(intent, node)
                }.getOrElse {
                    HLog.w(TAG, "open $uri failed", it)
                    cont.resume(false)
                    return@suspendCancellableCoroutine
                }
                cont.invokeOnCancellation { future.cancel(true) }
                future.addListener({
                    val ok = runCatching { future.get() }.onFailure { HLog.w(TAG, "open $uri failed", it) }.isSuccess
                    if (ok) HLog.i(TAG, "opened $uri on $node")
                    if (cont.isActive) cont.resume(ok)
                }, Runnable::run)
            }
        }
        if (result == null) {
            HLog.w(TAG, "open $uri timed out after ${timeoutMs / 1000} s on $node")
            return false
        }
        return result
    }

    private companion object {
        const val TAG = "Heartline/Open"
        const val OPEN_TIMEOUT_MS = 4_000L
    }
}

/** Deep links understood by each app's MainActivity. */
object DeepLinks {
    const val SCHEME = "heartline"
    const val WATCH_HOST = "watch"
    const val PHONE_HOST = "phone"

    fun watch(route: String) = "$SCHEME://$WATCH_HOST/$route"

    fun phone(route: String) = "$SCHEME://$PHONE_HOST/$route"

    /** The route part of a heartline:// link for [host], or null for anything else. */
    fun route(uri: Uri?, host: String): String? =
        uri?.takeIf { it.scheme == SCHEME && it.host == host }?.let { u ->
            val path = u.encodedPath.orEmpty().trimStart('/')
            if (u.encodedQuery.isNullOrEmpty()) path else "$path?${u.encodedQuery}"
        }?.takeIf { it.isNotEmpty() }
}
