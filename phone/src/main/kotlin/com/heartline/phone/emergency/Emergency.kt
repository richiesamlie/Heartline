// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.emergency

import com.heartline.shared.hr.AlertKind
import com.heartline.shared.hr.HealthAlert
import com.heartline.shared.hr.VitalAlert
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

const val SMS_LANG_AUTO = "auto"
const val SMS_LANG_EN = "en"
const val SMS_LANG_ZH_CN = "zh-CN"

/** Stable trigger identifiers stored in Room and sent over `/hl/v1/help`; UI maps them to XML strings. */
enum class Trigger {
    HIGH,
    LOW,
    OXYGEN,
    PRESSURE,
    SOS,
    SAFE,
    TEST,
    ;

    companion object {
        fun fromCode(code: String): Trigger? = entries.firstOrNull { it.name == code }
    }
}

/** Stable episode lifecycle codes stored in Room and sent over `/hl/v1/help`. */
object EmergencyPhase {
    const val DETECTED = "Detected"
    const val CHECKING = "Checking"
    const val COUNTDOWN = "Countdown"
    const val MANUAL_ONLY = "Manual only"
    const val SUBMITTING = "Submitting"
    const val SUBMITTED = "Submitted"
    const val SENT = "Sent"
    const val DELIVERED = "Delivered"
    const val FAILED = "Failed"
    const val PARTIAL = "Partial"
    const val UNKNOWN = "Unknown"
    const val CHECK_DELIVERY = "Check delivery"
    const val CANCELLED = "Cancelled"
    const val EXPIRED = "Expired"
    const val UNAVAILABLE = "Unavailable"
    const val REPLACED_BY_SOS = "Replaced by SOS"
    const val TOO_LATE = "Too late"
    const val PRACTICE_COMPLETE = "Practice complete"
    const val REVIEW_CONTACTS = "Review contacts"
    const val FINISH_SETUP = "Finish setup"
    const val NO_ACTIVE_CONTACTS = "No active contacts"
    const val ALREADY_REQUESTED = "Already requested"
    const val CONFIRM_ON_PHONE = "Confirm on phone"
    const val WAITING_FOR_SETTINGS = "Waiting for settings"
    const val OFF = "Off"
}

/** Stable episode origins stored in Room. */
object EmergencyOrigin {
    const val PHONE = "Phone"
    const val WATCH = "Watch"
    const val HEALTH_ALERT = "Health alert"
    const val LOCATION_UPDATE = "Location update"
}

/** Stable per-SMS-part delivery states stored in Room. */
object DeliveryState {
    const val UNKNOWN = "Unknown"
    const val SUBMITTED = "Submitted"
    const val SENT = "Sent"
    const val DELIVERED = "Delivered"
    const val FAILED = "Failed"
    const val UNDELIVERABLE = "Undeliverable"
    const val FAILED_CODE_PREFIX = "Failed:"
    const val FAILED_RADIO_OFF = "Failed:radio_off"
    const val FAILED_NO_SERVICE = "Failed:no_service"
    const val FAILED_LIMIT_EXCEEDED = "Failed:limit"
    const val FAILED_NUMBER_BLOCKED = "Failed:blocked"
}

/** High-level readiness state mapped to localized copy in the UI layer. */
enum class EmergencyReadiness {
    NOT_SET_UP,
    OFF,
    FINISH_SETUP,
    ACTION_REQUIRED_SMS,
    ACTION_REQUIRED_SIM,
    ACTION_REQUIRED_SMS_UNAVAILABLE,
    ACTION_REQUIRED_NOTIFICATIONS,
    ACTION_REQUIRED_ALARMS,
    MANUAL_SOS,
    CONFIRM_EACH,
    CONFIGURED_FINISH_SETUP,
    AUTOMATIC_READY,
    REVIEW_SETTINGS,
    ;

    val isActionRequired: Boolean
        get() = this in ACTION_REQUIRED_STATES

    companion object {
        private val ACTION_REQUIRED_STATES = setOf(
            ACTION_REQUIRED_SMS,
            ACTION_REQUIRED_SIM,
            ACTION_REQUIRED_SMS_UNAVAILABLE,
            ACTION_REQUIRED_NOTIFICATIONS,
            ACTION_REQUIRED_ALARMS,
            REVIEW_SETTINGS,
        )
    }
}

@Serializable
data class Fields(
    val name: Boolean = true,
    val age: Boolean = false,
    val time: Boolean = true,
    val type: Boolean = false,
    val value: Boolean = false,
    val assessment: Boolean = false,
    val location: Boolean = false,
    val link: Boolean = false,
    val note: String = "",
    val followUp: Boolean = false,
) {
    val needsLocation
        get() = location || link
}

@Serializable
data class Contact(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val number: String = "",
    val relation: String = "",
    val active: Boolean = true,
    val smsLanguage: String = SMS_LANG_AUTO,
    val fields: Fields? = null,
)

@Serializable
data class Protection(
    val enabled: Boolean = false,
    val contacts: List<Contact> = emptyList(),
    val defaults: Fields = Fields(),
    val triggers: Set<Trigger> = emptySet(),
    val sim: Int = -1,
    val backgroundLocation: Boolean = false,
    val direct: Boolean = false,
    val revision: String = UUID.randomUUID().toString(),
) {
    val active
        get() = contacts.filter { it.active }

    val ready
        get() = enabled && active.size in 1..3

    fun locationSelected(): Boolean = active.any { (it.fields ?: defaults).needsLocation }
}

@Serializable
data class Signal(val kind: Trigger, val value: String = "", val record: String? = null)

/** Domain representation of a stored emergency event (decoupled from Room). */
data class EmergencyEpisode(
    val id: String,
    val at: Long,
    val signals: List<Signal>,
    val phase: String,
    val revision: String,
    val due: Long,
    val boot: Int,
    val origin: String,
) {
    fun isTest(): Boolean = signals.singleOrNull()?.kind == Trigger.TEST

    fun canPrepare(): Boolean =
        origin != EmergencyOrigin.LOCATION_UPDATE &&
            signals.isNotEmpty() &&
            signals.none { it.kind == Trigger.SAFE || it.kind == Trigger.TEST }

    /** Whether a manual SMS draft can be prepared (allows TEST messages while keeping SAFE and location updates excluded). */
    fun canDraft(): Boolean = origin != EmergencyOrigin.LOCATION_UPDATE && (isTest() || canPrepare())
}

internal class MissingContactKey : java.security.GeneralSecurityException()

internal class InvalidContactData : java.security.GeneralSecurityException()

@androidx.annotation.StringRes
internal fun contactFailureRes(error: Throwable): Int {
    if (error is kotlinx.coroutines.CancellationException) throw error
    return when (error) {
        is android.security.keystore.UserNotAuthenticatedException -> com.heartline.phone.R.string.emergency_err_unlock_device
        is MissingContactKey, is android.security.keystore.KeyPermanentlyInvalidatedException ->
            com.heartline.phone.R.string.emergency_err_key_missing
        is InvalidContactData, is javax.crypto.AEADBadTagException, is kotlinx.serialization.SerializationException ->
            com.heartline.phone.R.string.emergency_err_data_unverified
        is android.database.sqlite.SQLiteException -> com.heartline.phone.R.string.emergency_err_storage
        is java.security.GeneralSecurityException, is java.security.ProviderException ->
            com.heartline.phone.R.string.emergency_err_keystore_unavailable
        else -> com.heartline.phone.R.string.emergency_err_load_generic
    }
}

/** Domain representation of a per-recipient SMS segment receipt (decoupled from Room). */
data class EmergencyReceipt(
    val event: String,
    val person: String,
    val part: Int,
    val status: String,
)

fun HealthAlert.signal(now: Long): Signal? {
    if (now - atMs !in -10_000L..120_000L || trend != null) return null
    if (bpRecordId != null) {
        if (bpSystolic == null || bpDiastolic == null || vital != null) return null
        return Signal(Trigger.PRESSURE, "$bpSystolic/$bpDiastolic mmHg", bpRecordId)
    }
    if (vital != null) {
        val percent = value ?: return null
        if (vital != VitalAlert.SPO2_LOW || !(percent > 0f && percent <= 100f)) return null
        return Signal(Trigger.OXYGEN, "${percent.toInt()}%")
    }
    val rate = bpm ?: return null
    val limit = threshold ?: return null
    return when {
        kind == AlertKind.HIGH_HEART_RATE && rate > limit -> Signal(Trigger.HIGH, "$rate bpm")
        kind == AlertKind.LOW_HEART_RATE && rate in 1 until limit -> Signal(Trigger.LOW, "$rate bpm")
        else -> null
    }
}

data class Point(val coordinates: String, val at: Long, val accuracy: Int)

// Allow for movement since capture. Discard old fixes even when GPS reported low uncertainty.
internal fun List<Point>.bestFix(now: Long): Point? =
    filter { now - it.at in 0L..300_000L && it.accuracy in 1..3_000 }
        .minByOrNull { it.accuracy + (now - it.at) / 500.0 }

internal fun Point.improves(previous: Point): Boolean =
    at > previous.at && accuracy in 1..50 && accuracy * 2 < previous.accuracy

/** Localized SMS text templates resolved from XML resources for the target language. */
data class EmergencySmsCopy(
    val brand: String = "Heartline",
    val testOnly: String,
    val safeNow: String,
    val needHelp: String,
    val thisIsName: (String) -> String,
    val age: (Int) -> String,
    val alertTime: (String) -> String,
    val alertType: (String) -> String,
    val readingValue: (String) -> String,
    val triggerLabel: (Trigger) -> String,
    val estimatedValue: (String) -> String,
    val assessmentPressure: String,
    val assessmentOxygen: String,
    val assessmentHeartRate: String,
    val locationUpdateHeader: String,
    val locationExact: String,
    val locationEstimated: String,
    val locationApproximate: String,
    val locationLowAccuracy: String,
    val locationVeryRough: String,
    val locationPrecisionMeters: (String, Int) -> String,
    val locationPrecisionMetersAgo: (String, Int, Long) -> String,
    val footerAutomatic: String,
    val footerManual: String,
)

fun formatEmergencyMessage(
    copy: EmergencySmsCopy,
    contact: Contact,
    defaults: Fields,
    signals: List<Signal>,
    at: Long,
    name: String = "",
    age: Int? = null,
    point: Point? = null,
    automatic: Boolean = false,
    update: Boolean = false,
    now: Long = System.currentTimeMillis(),
): String {
    val f = contact.fields ?: defaults
    fun date(ms: Long) =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm XXX")
            .withZone(ZoneId.systemDefault())
            .format(Instant.ofEpochMilli(ms))
    val kind = if (update) Trigger.SOS else signals.first().kind
    return buildList {
        val footer = if (automatic) copy.footerAutomatic else copy.footerManual
        if (!update) {
            if (kind == Trigger.TEST) {
                add(copy.testOnly)
                add(footer)
                return@buildList
            }
            if (f.name && name.isNotBlank()) add(copy.thisIsName(name))
            if (kind == Trigger.SAFE) {
                add(copy.safeNow)
                add(footer)
                return@buildList
            }
            add(copy.needHelp)
            if (f.age && age != null) add(copy.age(age))
            if (f.time) add(copy.alertTime(date(at)))
            for (s in signals) {
                if (s.kind == Trigger.SOS) continue
                if (f.type) add(copy.alertType(copy.triggerLabel(s.kind)))
                if (f.value && s.value.isNotBlank()) {
                    add(
                        if (s.kind == Trigger.PRESSURE) {
                            copy.estimatedValue(s.value)
                        } else {
                            copy.readingValue(s.value)
                        },
                    )
                }
                if (f.assessment && s.kind != Trigger.SOS) {
                    add(
                        when (s.kind) {
                            Trigger.PRESSURE -> copy.assessmentPressure
                            Trigger.OXYGEN -> copy.assessmentOxygen
                            else -> copy.assessmentHeartRate
                        },
                    )
                }
            }
        } else {
            add(copy.locationUpdateHeader)
        }
        if (point != null && f.needsLocation) {
            val minutes = ((now - point.at) / 60_000L).coerceAtLeast(0L)
            val label = when {
                point.accuracy <= 20 -> copy.locationExact
                point.accuracy <= 50 -> copy.locationEstimated
                point.accuracy <= 150 -> copy.locationApproximate
                point.accuracy <= 500 -> copy.locationLowAccuracy
                else -> copy.locationVeryRough
            }
            add(
                if (minutes > 0L) {
                    copy.locationPrecisionMetersAgo(label, point.accuracy, minutes)
                } else {
                    copy.locationPrecisionMeters(label, point.accuracy)
                },
            )
            if (f.location) add(point.coordinates)
            if (f.link) add("https://maps.google.com/?q=${point.coordinates}")
        }
        if (!update && f.note.isNotBlank()) add(f.note)
        add(footer)
    }.joinToString("\n")
}

/** Monotonic time is valid only on the same boot. A late alarm cannot resurrect an incident. */
internal fun validDeadline(boot: Int, currentBoot: Int, remaining: Long, early: Boolean): Boolean =
    boot >= 0 && boot == currentBoot && remaining in -30_000L..(if (early) 60_000L else 0L)

internal fun carrierFailureCode(code: Int): String = when (code) {
    android.telephony.SmsManager.RESULT_ERROR_RADIO_OFF -> DeliveryState.FAILED_RADIO_OFF
    android.telephony.SmsManager.RESULT_ERROR_NO_SERVICE -> DeliveryState.FAILED_NO_SERVICE
    android.telephony.SmsManager.RESULT_ERROR_LIMIT_EXCEEDED -> DeliveryState.FAILED_LIMIT_EXCEEDED
    android.telephony.SmsManager.RESULT_ERROR_SHORT_CODE_NOT_ALLOWED,
    android.telephony.SmsManager.RESULT_ERROR_SHORT_CODE_NEVER_ALLOWED,
    -> DeliveryState.FAILED_NUMBER_BLOCKED
    else -> "${DeliveryState.FAILED_CODE_PREFIX}$code"
}

internal fun EmergencyReceipt.isFailed(): Boolean =
    status == DeliveryState.FAILED ||
        status.startsWith(DeliveryState.FAILED_CODE_PREFIX) ||
        status.startsWith("Failed · ")

/** A contact's delivery status is only as good as the least certain SMS segment. */
internal fun combinedStatus(parts: List<EmergencyReceipt>): String = when {
    parts.isEmpty() -> DeliveryState.UNKNOWN
    parts.any { it.isFailed() } -> DeliveryState.FAILED
    parts.any { it.status == DeliveryState.UNKNOWN } -> DeliveryState.UNKNOWN
    parts.all { it.status == DeliveryState.DELIVERED } -> DeliveryState.DELIVERED
    parts.any { it.status == DeliveryState.SUBMITTED } -> DeliveryState.SUBMITTED
    else -> DeliveryState.SENT
}

internal fun deliveryState(parts: List<EmergencyReceipt>): String = when {
    parts.isEmpty() -> EmergencyPhase.UNKNOWN
    parts.all { it.isFailed() } -> EmergencyPhase.FAILED
    parts.any { it.isFailed() } -> EmergencyPhase.PARTIAL
    else -> combinedStatus(parts)
}

internal val deliveryPhases = setOf(
    EmergencyPhase.SUBMITTED,
    EmergencyPhase.SENT,
    EmergencyPhase.DELIVERED,
    EmergencyPhase.PARTIAL,
    EmergencyPhase.UNKNOWN,
    EmergencyPhase.CHECK_DELIVERY,
)

internal fun EmergencyEpisode.blocks(kind: Trigger): Boolean =
    phase in deliveryPhases && signals.any { it.kind == kind }

internal fun EmergencyEpisode.eligible(p: Protection, currentBoot: Int): Boolean =
    boot >= 0 &&
        boot == currentBoot &&
        revision == p.revision &&
        p.ready &&
        signals.isNotEmpty() &&
        signals.all { it.kind in p.triggers && it.kind in Trigger.entries.take(4) }

internal fun normalizeDigits(value: String): String =
    value.filterNot { it in "\u200e\u200f\u202a\u202b\u202c\u2066\u2067\u2068\u2069" }
        .map { it.digitToIntOrNull()?.digitToChar() ?: if (it.isWhitespace()) ' ' else it }
        .joinToString("")
