// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.emergency

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.content.res.Resources
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.SystemClock
import android.provider.Settings
import android.service.quicksettings.TileService
import android.telephony.SmsManager
import android.telephony.SmsMessage
import android.telephony.SubscriptionManager
import androidx.core.app.NotificationCompat
import androidx.core.location.LocationManagerCompat
import com.heartline.logging.HLog
import com.heartline.phone.BuildConfig
import com.heartline.phone.R
import com.heartline.phone.di.APP_SCOPE
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.mp.KoinPlatform
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.ceil

internal const val EMERGENCY_CHANNEL = "trusted_contacts"
internal const val EMERGENCY_NOTICE_ID = 7198

/** Decouples non-UI emergency services from EmergencyActivity inside ui/emergency/. */
object EmergencyIntents {
    @Volatile
    internal var openHelpFactory: ((Context, Boolean, Boolean, Boolean) -> Intent)? = null

    fun openHelp(
        context: Context,
        history: Boolean = false,
        practice: Boolean = false,
        delivery: Boolean = false,
    ): Intent =
        openHelpFactory?.invoke(context, history, practice, delivery)
            ?: Intent().setClassName(context, "com.heartline.phone.ui.emergency.EmergencyActivity")
                .putExtra("history", history)
                .putExtra("practice", practice)
                .putExtra("delivery", delivery)
                .apply {
                    if (context !is Activity) {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    }
                }
}

internal fun Context.reviewedAccess() {
    getSharedPreferences("access", 0)
        .edit()
        .putInt("reviewed", BuildConfig.VERSION_CODE)
        .apply()
}

internal fun Context.allowed(name: String): Boolean =
    checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED

internal fun Context.boot(): Int =
    runCatching { Settings.Global.getInt(contentResolver, Settings.Global.BOOT_COUNT, -1) }.getOrDefault(-1)

internal fun Context.exact(): Boolean =
    Build.VERSION.SDK_INT < 31 ||
        runCatching { getSystemService(AlarmManager::class.java).canScheduleExactAlarms() }.getOrDefault(false)

internal fun Context.alertable(): Boolean = runCatching {
    val n = getSystemService(NotificationManager::class.java)
    n.createNotificationChannel(
        NotificationChannel(EMERGENCY_CHANNEL, getString(R.string.emergency_channel_name), NotificationManager.IMPORTANCE_HIGH),
    )
    n.areNotificationsEnabled() &&
        (n.getNotificationChannel(EMERGENCY_CHANNEL)?.importance ?: 0) >= NotificationManager.IMPORTANCE_DEFAULT
}.getOrDefault(false)

internal fun defaultSim(): Int = runCatching { SubscriptionManager.getDefaultSmsSubscriptionId() }.getOrDefault(-1)

internal fun Context.direct(p: Protection): Boolean =
    BuildConfig.DIRECT_SMS &&
        p.direct &&
        allowed(Manifest.permission.SEND_SMS) &&
        p.sim >= 0 &&
        defaultSim() == p.sim &&
        packageManager.hasSystemFeature(
            if (Build.VERSION.SDK_INT >= 33) {
                PackageManager.FEATURE_TELEPHONY_MESSAGING
            } else {
                PackageManager.FEATURE_TELEPHONY
            },
        )

internal fun Context.automatic(p: Protection): Boolean =
    direct(p) && exact() && alertable() && boot() >= 0

@Suppress("DEPRECATION")
internal fun Context.sms(sim: Int): SmsManager =
    if (Build.VERSION.SDK_INT >= 31) {
        getSystemService(SmsManager::class.java).createForSubscriptionId(sim)
    } else {
        SmsManager.getSmsManagerForSubscriptionId(sim)
    }

/** Resolves localized SMS templates from XML resources, honoring per-contact language overrides. */
internal fun Context.resolveSmsCopy(smsLanguage: String): EmergencySmsCopy {
    val res: Resources = if (smsLanguage.isBlank() || smsLanguage == SMS_LANG_AUTO) {
        resources
    } else {
        val locale = Locale.forLanguageTag(smsLanguage)
        val cfg = Configuration(resources.configuration).apply { setLocale(locale) }
        createConfigurationContext(cfg).resources
    }
    return EmergencySmsCopy(
        testOnly = res.getString(R.string.emergency_sms_test_only),
        safeNow = res.getString(R.string.emergency_sms_safe_now),
        needHelp = res.getString(R.string.emergency_sms_need_help),
        thisIsName = { name -> res.getString(R.string.emergency_sms_this_is, name) },
        age = { years -> res.getString(R.string.emergency_sms_age, years) },
        alertTime = { time -> res.getString(R.string.emergency_sms_alert_time, time) },
        alertType = { label -> res.getString(R.string.emergency_sms_alert_type, label) },
        readingValue = { value -> res.getString(R.string.emergency_sms_reading, value) },
        triggerLabel = { kind ->
            res.getString(
                when (kind) {
                    Trigger.HIGH -> R.string.emergency_trigger_high
                    Trigger.LOW -> R.string.emergency_trigger_low
                    Trigger.OXYGEN -> R.string.emergency_trigger_oxygen
                    Trigger.PRESSURE -> R.string.emergency_trigger_pressure
                    Trigger.SOS -> R.string.emergency_trigger_sos
                    Trigger.SAFE -> R.string.emergency_trigger_safe
                    Trigger.TEST -> R.string.emergency_trigger_test
                },
            )
        },
        estimatedValue = { value -> res.getString(R.string.emergency_sms_estimated, value) },
        assessmentPressure = res.getString(R.string.emergency_sms_assess_pressure),
        assessmentOxygen = res.getString(R.string.emergency_sms_assess_oxygen),
        assessmentHeartRate = res.getString(R.string.emergency_sms_assess_hr),
        locationUpdateHeader = res.getString(R.string.emergency_sms_location_update),
        locationExact = res.getString(R.string.emergency_sms_loc_exact),
        locationEstimated = res.getString(R.string.emergency_sms_loc_estimated),
        locationApproximate = res.getString(R.string.emergency_sms_loc_approximate),
        locationLowAccuracy = res.getString(R.string.emergency_sms_loc_low),
        locationVeryRough = res.getString(R.string.emergency_sms_loc_rough),
        locationPrecisionMeters = { label, meters -> res.getString(R.string.emergency_sms_loc_meters, label, meters) },
        locationPrecisionMetersAgo = { label, meters, minutes ->
            res.getString(R.string.emergency_sms_loc_meters_ago, label, meters, minutes)
        },
        footerAutomatic = res.getString(R.string.emergency_sms_footer_auto),
        footerManual = res.getString(R.string.emergency_sms_footer_manual),
    )
}

internal fun Context.emergencyCommand(
    action: String,
    id: String,
    who: String = "-",
    index: Int = 0,
): PendingIntent {
    val intent = Intent(this, HelpReceiver::class.java)
        .setAction(action)
        .setData(
            Uri.Builder()
                .scheme("hlhelp")
                .authority("local")
                .appendPath(id)
                .appendPath(who)
                .appendPath(index.toString())
                .build(),
        )
    // Only the explicit, non-exported delivery receiver accepts carrier-supplied PDU extras.
    val flags = when {
        action != "delivery" -> PendingIntent.FLAG_IMMUTABLE
        Build.VERSION.SDK_INT >= 31 -> PendingIntent.FLAG_MUTABLE
        else -> 0
    }
    return PendingIntent.getBroadcast(this, 0, intent, flags or PendingIntent.FLAG_UPDATE_CURRENT)
}

@SuppressLint("MissingPermission")
internal fun Context.notifyHelp(
    e: EmergencyEpisode,
    title: String,
    body: String,
    countdown: Boolean = false,
) {
    val open = PendingIntent.getActivity(
        this,
        REQUEST_NOTIFY_OPEN,
        if (countdown) {
            EmergencyIntents.openHelp(this)
        } else {
            EmergencyIntents.openHelp(this, history = true).putExtra("event", e.id)
        },
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
    val builder = NotificationCompat.Builder(this, EMERGENCY_CHANNEL)
        .setSmallIcon(R.drawable.ic_heart)
        .setContentTitle(title)
        .setContentText(body)
        .setContentIntent(open)
        .setOnlyAlertOnce(countdown)
        .setVisibility(NotificationCompat.VISIBILITY_SECRET)
        .setLocalOnly(true)
        .setOngoing(countdown)
        .setAutoCancel(!countdown)
    if (countdown) {
        val deadline = System.currentTimeMillis() + e.due - SystemClock.elapsedRealtime()
        val redacted = NotificationCompat.Builder(this, EMERGENCY_CHANNEL)
            .setSmallIcon(R.drawable.ic_heart)
            .setContentTitle(getString(R.string.emergency_notify_public_title))
            .setContentText(getString(R.string.emergency_notify_public_body))
            .setContentIntent(open)
            .setLocalOnly(true)
            .setOngoing(true)
            .setWhen(deadline)
            .setUsesChronometer(true)
            .setChronometerCountDown(true)
            .build()
        builder
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(redacted)
            .setWhen(deadline)
            .setUsesChronometer(true)
            .setChronometerCountDown(true)
            .addAction(0, getString(R.string.emergency_action_safe), emergencyCommand("cancel", e.id))
            .addAction(0, getString(R.string.emergency_action_review), open)
    }
    getSystemService(NotificationManager::class.java).notify(EMERGENCY_NOTICE_ID, builder.build())
}

@SuppressLint("MissingPermission")
internal suspend fun Context.position(): Point? = coroutineScope {
    if (!allowed(Manifest.permission.ACCESS_COARSE_LOCATION)) return@coroutineScope null
    val manager = getSystemService(LocationManager::class.java)
    val enabled = runCatching { manager.getProviders(true) }.getOrDefault(emptyList())
    val sources = listOf(LocationManager.GPS_PROVIDER, "fused", LocationManager.NETWORK_PROVIDER)
        .filter { it in enabled }
    val cached = enabled.mapNotNull { runCatching { manager.getLastKnownLocation(it) }.getOrNull() }
    val fresh = sources.map { provider ->
        async {
            try {
                withTimeoutOrNull(4_500L) {
                    suspendCancellableCoroutine<Location?> { cont ->
                        val cancel = CancellationSignal()
                        cont.invokeOnCancellation { cancel.cancel() }
                        LocationManagerCompat.getCurrentLocation(
                            manager,
                            provider,
                            cancel,
                            { r -> r.run() },
                        ) { loc ->
                            if (cont.isActive) cont.resume(loc)
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        }
    }.awaitAll().filterNotNull()
    val elapsed = SystemClock.elapsedRealtimeNanos()
    val now = System.currentTimeMillis()
    if (!allowed(Manifest.permission.ACCESS_COARSE_LOCATION)) return@coroutineScope null
    val minElapsed = (elapsed - 300_000_000_000L).coerceAtLeast(1L)
    (cached + fresh).mapNotNull { loc ->
        if (
            loc.latitude !in -90.0..90.0 ||
            loc.longitude !in -180.0..180.0 ||
            !loc.hasAccuracy() ||
            !(loc.accuracy > 0f && loc.accuracy <= 3_000f) ||
            loc.elapsedRealtimeNanos !in minElapsed..elapsed
        ) {
            return@mapNotNull null
        }
        Point(
            coordinates = "${loc.latitude},${loc.longitude}",
            at = now - (elapsed - loc.elapsedRealtimeNanos) / 1_000_000L,
            accuracy = ceil(loc.accuracy).toInt(),
        )
    }.bestFix(now)
}

class HelpReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val args = intent.data?.pathSegments ?: return
        if (args.size != 3) return
        val code = resultCode
        // Keep the CPU awake only across the asynchronous handoff from the wakeup alarm.
        val wake = if (intent.action == "expire") {
            runCatching {
                val power = context.getSystemService(android.os.PowerManager::class.java)
                power.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "Heartline:EmergencyDispatch")
                    .apply { acquire(9_000L) }
            }.getOrNull()
        } else {
            null
        }
        val pending = goAsync()
        val koin = KoinPlatform.getKoin()
        koin.get<CoroutineScope>(APP_SCOPE).launch {
            try {
                val center = koin.get<EmergencyCenter>()
                when (intent.action) {
                    "cancel" -> center.cancel(args[0])
                    "expire" -> center.expire(args[0])
                    "delivery" -> {
                        val pdu = intent.getByteArrayExtra("pdu") ?: return@launch
                        val format = intent.getStringExtra("format") ?: return@launch
                        val report = SmsMessage.createFromPdu(pdu, format) ?: return@launch
                        if (report.isStatusReportMessage) {
                            HLog.i("Heartline/Emergency", "Delivery part=${args[2]} status=${report.status}")
                            when {
                                report.status == 0 -> center.receipt(args[0], args[1], args[2].toInt(), DeliveryState.DELIVERED)
                                format == "3gpp" && report.status in 64..127 ->
                                    center.receipt(args[0], args[1], args[2].toInt(), DeliveryState.UNDELIVERABLE)
                            }
                        }
                    }
                    "sent" -> {
                        HLog.i("Heartline/Emergency", "Carrier response part=${args[2]} result=$code")
                        center.receipt(
                            args[0],
                            args[1],
                            args[2].toInt(),
                            if (code == Activity.RESULT_OK) DeliveryState.SENT else carrierFailureCode(code),
                        )
                    }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                HLog.w("Heartline/Emergency", "Dispatch failed: ${failure.javaClass.simpleName}")
            } finally {
                runCatching { if (wake?.isHeld == true) wake.release() }
                pending.finish()
            }
        }
    }
}

class EmergencyBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val pending = goAsync()
        val koin = KoinPlatform.getKoin()
        koin.get<CoroutineScope>(APP_SCOPE).launch {
            try {
                koin.get<EmergencyCenter>().recover()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                HLog.w("Heartline/Emergency", "Boot recovery failed: ${failure.javaClass.simpleName}")
            } finally {
                pending.finish()
            }
        }
    }
}

class HelpTile : TileService() {
    @Suppress("DEPRECATION")
    override fun onClick() {
        val open = EmergencyIntents.openHelp(this)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(
                PendingIntent.getActivity(
                    this,
                    REQUEST_TILE_OPEN,
                    open,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
        } else {
            startActivityAndCollapse(open)
        }
    }
}

private const val REQUEST_NOTIFY_OPEN = 1
private const val REQUEST_TILE_OPEN = 2
