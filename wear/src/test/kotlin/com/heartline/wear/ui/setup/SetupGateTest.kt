// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.ui.setup

import androidx.test.core.app.ApplicationProvider
import com.heartline.datalayer.RemoteOpener
import com.heartline.shared.sync.Hello
import com.heartline.shared.sync.InMemoryTransport
import com.heartline.shared.sync.LinkStage
import com.heartline.shared.sync.PeerDirectory
import com.heartline.shared.sync.PeerProbe
import com.heartline.shared.sync.PhoneStatus
import com.heartline.shared.sync.Protocol
import com.heartline.shared.sync.WatchLinkChecker
import com.heartline.wear.link.WatchLinkStore
import com.heartline.wear.sensor.FakeSensorGateway
import com.heartline.wear.sensor.SensorProblem
import com.heartline.wear.ui.setup.GateState
import com.heartline.wear.ui.setup.SetupGateViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class SetupGateTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Before fun setUp() = Dispatchers.setMain(Dispatchers.Unconfined)

    @After fun tearDown() = Dispatchers.resetMain()

    /** Clears the cached phone status before the store reads it. */
    private fun freshStore(): WatchLinkStore {
        context.getSharedPreferences("link", 0).edit().clear().commit()
        return WatchLinkStore(context)
    }

    private class Directory(val probe: PeerProbe) : PeerDirectory {
        override suspend fun probe() = probe
    }

    /** A phone that answers every hello with [status] (null: never answers). */
    private fun gate(
        probe: PeerProbe,
        status: PhoneStatus?,
        sensors: SensorProblem? = null,
        permissions: Boolean = true,
        store: WatchLinkStore = freshStore(),
    ): SetupGateViewModel {
        val (watchT, phoneT) = InMemoryTransport.pair()
        val scope = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined)
        phoneT.incoming.onEach { if (it.path == Protocol.HELLO && status != null) phoneT.send(Protocol.STATUS, Protocol.json.encodeToString(status).encodeToByteArray()) }.launchIn(scope)
        watchT.incoming.onEach { if (it.path == Protocol.STATUS) store.update(Protocol.json.decodeFromString(it.data.decodeToString())) }.launchIn(scope)
        val checker = WatchLinkChecker(Directory(probe), watchT, store.latest, { Hello(appVersion = "t") }, timeoutMs = 300)
        val opener = com.heartline.wear.link.PhoneOpener(RemoteOpener(context, com.heartline.datalayer.DataLayerTransport(context, Protocol.CAPABILITY_PHONE)), watchT)
        return SetupGateViewModel(checker, store, FakeSensorGateway(failure = sensors), opener) { permissions }
    }

    private fun SetupGateViewModel.settle(): GateState = runBlocking {
        check()
        withTimeout(5_000) { state.first { it !is GateState.CheckingPhone && it !is GateState.CheckingSensors } }
    }

    private val complete = PhoneStatus(onboarded = true, termsAccepted = true, profileComplete = true)

    @Test fun readyWhenPhoneSetUpAndSensorsOk() = assertEquals(GateState.Ready(offline = false), gate(PeerProbe.REACHABLE, complete).settle())

    @Test fun incompleteProfileBlocks() =
        assertEquals(GateState.SetupIncomplete(complete.copy(profileComplete = false)), gate(PeerProbe.REACHABLE, complete.copy(profileComplete = false)).settle())

    @Test fun termsNotAcceptedBlocks() =
        assertEquals(GateState.SetupIncomplete(complete.copy(termsAccepted = false)), gate(PeerProbe.REACHABLE, complete.copy(termsAccepted = false)).settle())

    @Test fun devModeOffShowsGuide() = assertEquals(GateState.SensorIssue(SensorProblem.SDK_POLICY), gate(PeerProbe.REACHABLE, complete, SensorProblem.SDK_POLICY).settle())

    @Test fun missingPermissionsAsked() = assertEquals(GateState.NeedsPermissions, gate(PeerProbe.REACHABLE, complete, permissions = false).settle())

    @Test fun noPhoneOnFirstRunBlocks() = assertEquals(GateState.PhoneProblem(LinkStage.NO_DEVICE), gate(PeerProbe.NO_DEVICE, complete).settle())

    @Test fun silentPhoneAppBlocks() = assertEquals(GateState.PhoneProblem(LinkStage.NO_RESPONSE), gate(PeerProbe.REACHABLE, null).settle())

    @Test fun phoneAwayAfterSetupRunsOffline() {
        val store = freshStore()
        store.update(complete)
        assertEquals(GateState.Ready(offline = true), gate(PeerProbe.NO_DEVICE, complete, store = store).settle())
    }

    @Test fun overlappingRecheckSensorsCancelsStaleProbe() = runBlocking {
        val store = freshStore()
        val (watchT, phoneT) = InMemoryTransport.pair()
        val scope = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined)
        phoneT.incoming.onEach {
            if (it.path == Protocol.HELLO) phoneT.send(Protocol.STATUS, Protocol.json.encodeToString(complete).encodeToByteArray())
        }.launchIn(scope)
        watchT.incoming.onEach {
            if (it.path == Protocol.STATUS) store.update(Protocol.json.decodeFromString(it.data.decodeToString()))
        }.launchIn(scope)
        val checker = WatchLinkChecker(Directory(PeerProbe.REACHABLE), watchT, store.latest, { Hello(appVersion = "t") }, timeoutMs = 300)
        val opener = com.heartline.wear.link.PhoneOpener(
            RemoteOpener(context, com.heartline.datalayer.DataLayerTransport(context, Protocol.CAPABILITY_PHONE)),
            watchT
        )
        val firstStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val firstGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        var calls = 0
        var firstCancelled = false
        val gateway = object : com.heartline.wear.sensor.SensorGateway {
            override val state = kotlinx.coroutines.flow.MutableStateFlow<com.heartline.wear.sensor.GatewayState>(
                com.heartline.wear.sensor.GatewayState.Disconnected
            )

            override fun connect() = Unit

            override fun disconnect() = Unit

            override fun resolve(activity: android.app.Activity) = Unit

            override suspend fun probeHealth(): SensorProblem? {
                val n = ++calls
                if (n == 1) {
                    firstStarted.complete(Unit)
                    return try {
                        firstGate.await()
                        SensorProblem.SDK_POLICY
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        firstCancelled = true
                        throw e
                    }
                }
                return null
            }
        }
        val vm = SetupGateViewModel(checker, store, gateway, opener) { true }
        vm.check()
        firstStarted.await()
        assertEquals(GateState.CheckingSensors, vm.state.value)

        vm.recheckSensors()
        val settled = withTimeout(5_000) {
            vm.state.first { it !is GateState.CheckingPhone && it !is GateState.CheckingSensors }
        }
        assertEquals(GateState.Ready(offline = false), settled)
        assertEquals(true, firstCancelled)
        assertEquals(2, calls)
    }

    @Test fun setupCompleteWatchOverlapsSensorProbeWithLinkCheck() = runBlocking {
        val store = freshStore()
        store.update(complete)
        val (watchT, _) = InMemoryTransport.pair()
        val helloEntered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val allowHelloFinish = kotlinx.coroutines.CompletableDeferred<Unit>()
        val probeStartedDuringHello = kotlinx.coroutines.CompletableDeferred<Unit>()
        val directory = object : PeerDirectory {
            override suspend fun probe(): PeerProbe {
                helloEntered.complete(Unit)
                allowHelloFinish.await()
                return PeerProbe.NO_DEVICE
            }
        }
        val checker = WatchLinkChecker(directory, watchT, store.latest, { Hello(appVersion = "t") }, timeoutMs = 300)
        val opener = com.heartline.wear.link.PhoneOpener(
            RemoteOpener(context, com.heartline.datalayer.DataLayerTransport(context, Protocol.CAPABILITY_PHONE)),
            watchT,
        )
        val gateway = object : com.heartline.wear.sensor.SensorGateway {
            override val state = kotlinx.coroutines.flow.MutableStateFlow<com.heartline.wear.sensor.GatewayState>(
                com.heartline.wear.sensor.GatewayState.Disconnected,
            )

            override fun connect() = Unit

            override fun disconnect() = Unit

            override fun resolve(activity: android.app.Activity) = Unit

            override suspend fun probeHealth(): SensorProblem? {
                probeStartedDuringHello.complete(Unit)
                return null
            }
        }
        val vm = SetupGateViewModel(checker, store, gateway, opener) { true }
        vm.check()
        helloEntered.await()
        withTimeout(1_000) { probeStartedDuringHello.await() }
        allowHelloFinish.complete(Unit)
        val settled = withTimeout(5_000) {
            vm.state.first { it !is GateState.CheckingPhone && it !is GateState.CheckingSensors }
        }
        assertEquals(GateState.Ready(offline = true), settled)
    }

    @Test fun unexpectedProbeExceptionTransitionsToSensorIssueInsteadOfCrashing() = runBlocking {
        val store = freshStore()
        store.update(complete)
        val (watchT, _) = InMemoryTransport.pair()
        val checker = WatchLinkChecker(Directory(PeerProbe.NO_DEVICE), watchT, store.latest, { Hello(appVersion = "t") }, timeoutMs = 100)
        val opener = com.heartline.wear.link.PhoneOpener(
            RemoteOpener(context, com.heartline.datalayer.DataLayerTransport(context, Protocol.CAPABILITY_PHONE)),
            watchT,
        )
        val gateway = object : com.heartline.wear.sensor.SensorGateway {
            override val state = kotlinx.coroutines.flow.MutableStateFlow<com.heartline.wear.sensor.GatewayState>(
                com.heartline.wear.sensor.GatewayState.Disconnected,
            )

            override fun connect() = Unit

            override fun disconnect() = Unit

            override fun resolve(activity: android.app.Activity) = Unit

            override suspend fun probeHealth(): SensorProblem? {
                throw IllegalStateException("unexpected sdk binder failure")
            }
        }
        val vm = SetupGateViewModel(checker, store, gateway, opener) { true }
        vm.check()
        val settled = withTimeout(5_000) {
            vm.state.first { it !is GateState.CheckingPhone && it !is GateState.CheckingSensors }
        }
        assertEquals(GateState.SensorIssue(SensorProblem.NOT_SUPPORTED), settled)

        vm.recheckSensors()
        val rechecked = withTimeout(5_000) {
            vm.state.first { it !is GateState.CheckingPhone && it !is GateState.CheckingSensors }
        }
        assertEquals(GateState.SensorIssue(SensorProblem.NOT_SUPPORTED), rechecked)
    }
}
