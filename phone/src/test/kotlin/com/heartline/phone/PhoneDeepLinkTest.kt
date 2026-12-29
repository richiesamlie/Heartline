// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone

import android.content.Intent
import android.net.Uri
import androidx.navigation.NavHostController
import androidx.navigation.compose.ComposeNavigator
import androidx.navigation.compose.composable
import androidx.navigation.createGraph
import androidx.test.core.app.ApplicationProvider
import com.heartline.datalayer.DeepLinks
import com.heartline.phone.nav.PhoneNav
import com.heartline.phone.nav.PhoneRoutes
import com.heartline.phone.ui.Routes
import com.heartline.phone.ui.resolvePhoneDeepLink
import com.heartline.shared.model.Metric
import com.heartline.shared.sync.SetupTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PhoneDeepLinkTest {
    @Test
    fun untrustedBrowsableLinksDowngradePrivilegedActionsAndBackStackWipe() {
        val install = resolvePhoneDeepLink("${PhoneNav.UPDATES_INSTALL_ROUTE}&src=widget", trusted = false)
        assertEquals(Routes.UPDATES, install.target)
        assertFalse(install.standalone)

        val spo2Measure = resolvePhoneDeepLink("${Routes.measure(Metric.SPO2)}?src=qs", trusted = false)
        assertEquals(Routes.metric(Metric.SPO2), spo2Measure.target)
        assertFalse(spo2Measure.standalone)

        val bpMeasure = resolvePhoneDeepLink(Routes.measure(Metric.BLOOD_PRESSURE), trusted = false)
        assertEquals(Routes.BLOOD_PRESSURE, bpMeasure.target)
        assertFalse(bpMeasure.standalone)

        val hrMeasure = resolvePhoneDeepLink(Routes.measure(Metric.HEART_RATE), trusted = false)
        assertEquals(Routes.HEART_RATE, hrMeasure.target)
        assertFalse(hrMeasure.standalone)
    }

    @Test
    fun trustedInternalLinksPreserveAutoActionsAndStandaloneBackStack() {
        val install = resolvePhoneDeepLink("${PhoneNav.UPDATES_INSTALL_ROUTE}&src=notif", trusted = true)
        assertEquals(PhoneNav.UPDATES_INSTALL_ROUTE, install.target)
        assertTrue(install.standalone)

        val spo2Measure = resolvePhoneDeepLink("${Routes.measure(Metric.SPO2)}?src=qs", trusted = true)
        assertEquals(Routes.measure(Metric.SPO2), spo2Measure.target)
        assertTrue(spo2Measure.standalone)
    }

    @Test
    fun internalLaunchBridgeIsSingleUse() {
        val nonce = InternalLaunchBridge.put("updates?install=true&src=notif", openAlerts = true)
        val first = InternalLaunchBridge.consume(nonce)
        assertEquals(InternalLaunchBridge.Payload("updates?install=true&src=notif", openAlerts = true), first)
        assertNull(InternalLaunchBridge.consume(nonce))
    }

    @Test
    fun recentsFlagSkipsInternalEntryTrampoline() {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(DeepLinks.phone("updates?install=true&src=notif")))
            .addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)
        val controller = Robolectric.buildActivity(InternalEntryActivity::class.java, intent).create()
        assertTrue(controller.get().isFinishing)
        assertNull(controller.get().intent.getStringExtra(PhoneNav.EXTRA_INTERNAL_NONCE))
    }

    @Test
    fun setupTargetsMapToRegisteredPhoneRoutes() {
        for (trusted in listOf(false, true)) {
            assertEquals(Routes.HOME, resolvePhoneDeepLink(SetupTarget.HOME.phoneRoute, trusted).target)
            assertEquals(Routes.PROFILE, resolvePhoneDeepLink(SetupTarget.PROFILE.phoneRoute, trusted).target)
            assertEquals(Routes.BP_CALIBRATION, resolvePhoneDeepLink(SetupTarget.BP_CALIBRATION.phoneRoute, trusted).target)
            assertEquals(Routes.DEV_MODE_HELP, resolvePhoneDeepLink(SetupTarget.DEV_MODE_HELP.phoneRoute, trusted).target)
            assertEquals(Routes.BP_CALIBRATION, resolvePhoneDeepLink(PhoneRoutes.BP_CALIBRATION, trusted).target)
            assertEquals(Routes.DEV_MODE_HELP, resolvePhoneDeepLink(PhoneRoutes.DEV_MODE_HELP, trusted).target)
            assertEquals(Routes.BP_CALIBRATION, resolvePhoneDeepLink(Routes.BP_CALIBRATION, trusted).target)
            assertEquals(Routes.DEV_MODE_HELP, resolvePhoneDeepLink(Routes.DEV_MODE_HELP, trusted).target)
        }
    }

    @Test
    fun everyWatchSetupTargetCanNavigateOnPhone() {
        val controller = NavHostController(ApplicationProvider.getApplicationContext())
        controller.navigatorProvider.addNavigator(ComposeNavigator())
        controller.graph = controller.createGraph(startDestination = Routes.HOME) {
            composable(Routes.HOME) {}
            composable(Routes.PROFILE) {}
            composable(Routes.BP_CALIBRATION) {}
            composable(Routes.DEV_MODE_HELP) {}
        }
        for (target in SetupTarget.entries) {
            val expected = when (target) {
                SetupTarget.HOME -> Routes.HOME
                SetupTarget.PROFILE -> Routes.PROFILE
                SetupTarget.BP_CALIBRATION -> Routes.BP_CALIBRATION
                SetupTarget.DEV_MODE_HELP -> Routes.DEV_MODE_HELP
            }
            controller.navigate(resolvePhoneDeepLink(target.phoneRoute, trusted = true).target)
            assertEquals(expected, controller.currentDestination?.route)
        }
    }
}
