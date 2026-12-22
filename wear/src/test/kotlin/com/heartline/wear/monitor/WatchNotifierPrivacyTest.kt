// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.monitor

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.heartline.shared.hr.AlertKind
import com.heartline.shared.hr.HealthAlert
import com.heartline.wear.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import kotlinx.coroutines.runBlocking

@RunWith(AndroidJUnit4::class)
class WatchNotifierPrivacyTest {
    @Test
    fun watchChannelsAndNotificationsHideDetailsOnLockScreen() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = app.getSystemService(NotificationManager::class.java)
        val shadows = shadowOf(manager)
        val notifier = WatchNotifier(app)

        assertEquals(Notification.VISIBILITY_PRIVATE, manager.getNotificationChannel(WatchNotifier.CHANNEL_MONITOR).lockscreenVisibility)
        assertEquals(Notification.VISIBILITY_PRIVATE, manager.getNotificationChannel(WatchNotifier.CHANNEL_ALERTS).lockscreenVisibility)
        assertEquals(Notification.VISIBILITY_PRIVATE, manager.getNotificationChannel(WatchNotifier.CHANNEL_DEVICES).lockscreenVisibility)

        assertEquals(Notification.VISIBILITY_PRIVATE, notifier.monitoring().visibility)

        notifier.alert(HealthAlert("w-alert-1", AlertKind.HIGH_HEART_RATE, 1_000L, bpm = 152))
        val alertNotif = shadows.getNotification("w-alert-1", 0)
        assertNotNull(alertNotif)
        assertEquals(Notification.VISIBILITY_PRIVATE, alertNotif.visibility)
        assertNotNull(alertNotif.publicVersion)
        val publicTitle = shadowOf(alertNotif.publicVersion).contentTitle.toString()
        assertEquals(app.getString(R.string.channel_alerts), publicTitle)
        assertFalse(publicTitle.contains("152"))

        notifier.calibrationRequest(2)
        assertEquals(Notification.VISIBILITY_PRIVATE, shadows.getNotification(WatchNotifier.CALIBRATION_ID).visibility)

        notifier.openRequest("ecg")
        assertEquals(Notification.VISIBILITY_PRIVATE, shadows.getNotification(WatchNotifier.OPEN_ID).visibility)
    }
}
