// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.datalayer

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.google.android.gms.wearable.Node
import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RemoteOpenerTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun fakeNode(id: String = "watch-1") = object : Node {
        override fun getId() = id
        override fun getDisplayName() = "Watch"
        override fun isNearby() = true
    }

    private class FakeFuture(private val completedImmediately: Boolean = false) : ListenableFuture<Void> {
        val cancelled = AtomicBoolean(false)
        private val listeners = mutableListOf<Pair<Runnable, Executor>>()
        private var done = completedImmediately

        override fun cancel(mayInterruptIfRunning: Boolean): Boolean {
            cancelled.set(true)
            done = true
            return true
        }

        override fun isCancelled() = cancelled.get()

        override fun isDone() = done

        override fun get(): Void? = null

        override fun get(timeout: Long, unit: TimeUnit): Void? = null

        override fun addListener(listener: Runnable, executor: Executor) {
            if (done) executor.execute(listener) else listeners += listener to executor
        }
    }

    @Test
    fun stuckOpenTimesOutAndCancelsFutureWithoutBlockingOtherOpens() = runBlocking {
        val transport = DataLayerTransport(context, "heartline_watch").apply {
            findOverride = { setOf(fakeNode()) }
        }
        val hungFuture = FakeFuture(completedImmediately = false)
        val fastFuture = FakeFuture(completedImmediately = true)
        val hungStarted = CompletableDeferred<Unit>()
        val opener = RemoteOpener(context, transport, timeoutMs = 150L).apply {
            startOverride = { intent, _ ->
                if (intent.data.toString().contains("hung")) {
                    hungStarted.complete(Unit)
                    hungFuture
                } else {
                    fastFuture
                }
            }
        }

        val first = async { opener.open("heartline://watch/remote/SPO2?session=hung") }
        hungStarted.await()
        // Concurrent second call must return immediately without head-of-line blocking behind first.
        assertTrue(opener.open("heartline://watch/remote/HEART_RATE?session=fast"))
        assertFalse(first.await())
        assertTrue(hungFuture.cancelled.get())
    }

    @Test
    fun openWithExplicitNodeIdSkipsPeerLookup() = runBlocking {
        var lookups = 0
        val transport = DataLayerTransport(context, "heartline_watch").apply {
            findOverride = {
                lookups++
                setOf(fakeNode("looked-up"))
            }
        }
        var targetNode: String? = null
        val opener = RemoteOpener(context, transport, timeoutMs = 150L).apply {
            startOverride = { _, node ->
                targetNode = node
                FakeFuture(completedImmediately = true)
            }
        }

        assertTrue(opener.open("heartline://watch/remote/HEART_RATE?session=s1", nodeId = "cached-node"))
        assertEquals("cached-node", targetNode)
        assertEquals(0, lookups)
    }

    @Test
    fun deepLinksRoutePreservesPercentEncodingAgainstParamSmuggling() {
        val uri = Uri.parse("heartline://watch/remote/SPO2?session=s1%26round%3D4%26capture%3Dbad&src=tile")
        val route = DeepLinks.route(uri, DeepLinks.WATCH_HOST)
        assertEquals("remote/SPO2?session=s1%26round%3D4%26capture%3Dbad&src=tile", route)
        val entry = com.heartline.shared.nav.EntryLinks.parse(route!!)
        assertNull(com.heartline.shared.measure.RemoteMeasureLink.parse(entry.route))
    }
}
