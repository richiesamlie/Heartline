// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.ui.emergency

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.Settings
import android.telephony.PhoneNumberUtils
import android.view.HapticFeedbackConstants
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.heartline.bubbles.icons.Group
import com.heartline.bubbles.icons.History
import com.heartline.bubbles.icons.Message
import com.heartline.bubbles.icons.NotificationsActive
import com.heartline.bubbles.icons.School
import com.heartline.bubbles.icons.Security
import com.heartline.logging.HLog
import com.heartline.phone.BuildConfig
import com.heartline.phone.R
import com.heartline.phone.emergency.Contact
import com.heartline.phone.emergency.DeliveryState
import com.heartline.phone.emergency.EmergencyEpisode
import com.heartline.phone.emergency.EmergencyIntents
import com.heartline.phone.emergency.EmergencyLocationStatus
import com.heartline.phone.emergency.EmergencyOrigin
import com.heartline.phone.emergency.EmergencyPhase
import com.heartline.phone.emergency.EmergencyReadiness
import com.heartline.phone.emergency.EmergencyReceipt
import com.heartline.phone.emergency.Fields
import com.heartline.phone.emergency.Point
import com.heartline.phone.emergency.Protection
import com.heartline.phone.emergency.SMS_LANG_AUTO
import com.heartline.phone.emergency.SMS_LANG_EN
import com.heartline.phone.emergency.SMS_LANG_ZH_CN
import com.heartline.phone.emergency.Signal
import com.heartline.phone.emergency.SmsStyle
import com.heartline.phone.emergency.Trigger
import com.heartline.phone.emergency.alertable
import com.heartline.phone.emergency.allowed
import com.heartline.phone.emergency.automatic
import com.heartline.phone.emergency.boot
import com.heartline.phone.emergency.combinedStatus
import com.heartline.phone.emergency.contactFailureRes
import com.heartline.phone.emergency.defaultSim
import com.heartline.phone.emergency.deliveryPhases
import com.heartline.phone.emergency.direct
import com.heartline.phone.emergency.exact
import com.heartline.phone.emergency.formatEmergencyMessage
import com.heartline.phone.emergency.isFailed
import com.heartline.phone.emergency.normalizeDigits
import com.heartline.phone.emergency.resolveSmsCopy
import com.heartline.phone.emergency.smsParts
import com.heartline.phone.ui.components.CardRow
import com.heartline.phone.ui.components.IconBadge
import com.heartline.phone.ui.components.PillButton
import com.heartline.phone.ui.components.RoundedCard
import com.heartline.phone.ui.components.TonalPillButton
import com.heartline.phone.ui.onboarding.ExploreHeartline
import com.heartline.phone.ui.onboarding.Illustration
import com.heartline.phone.ui.onboarding.Scene
import com.heartline.phone.ui.settings.ChoiceDialog
import com.heartline.phone.ui.settings.SwitchRow
import com.heartline.phone.ui.theme.AppTheme
import com.heartline.phone.ui.theme.HeartlineTheme
import com.heartline.phone.ui.theme.LocalReduceMotion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.koin.androidx.compose.koinViewModel
import java.text.DateFormat
import java.util.Date
import java.util.Locale

class EmergencyActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContent {
            AppTheme {
                val vm: EmergencyViewModel = koinViewModel()
                EmergencyScreen(
                    vm = vm,
                    initialPractice = intent.getBooleanExtra("practice", false),
                    initialDelivery = intent.getBooleanExtra("delivery", false),
                    initialHistory = intent.getBooleanExtra("history", false),
                    eventId = intent.getStringExtra("event"),
                    finish = ::finish,
                )
            }
        }
    }
}

internal enum class EmergencyPage {
    HUB,
    CONTACTS,
    CONTACT,
    AUTOMATIC,
    CONTENTS,
    LOCATION,
    DELIVERY,
    PRACTICE,
    ACTIVITY,
    EXPLORE,
    ;

    val parent: EmergencyPage
        get() = when (this) {
            CONTACT -> CONTACTS
            EXPLORE -> PRACTICE
            else -> HUB
        }
}

internal fun Trigger.labelRes(): Int = when (this) {
    Trigger.HIGH -> R.string.emergency_trigger_high
    Trigger.LOW -> R.string.emergency_trigger_low
    Trigger.OXYGEN -> R.string.emergency_trigger_oxygen
    Trigger.PRESSURE -> R.string.emergency_trigger_pressure
    Trigger.SOS -> R.string.emergency_trigger_sos
    Trigger.SAFE -> R.string.emergency_trigger_safe
    Trigger.TEST -> R.string.emergency_trigger_test
}

internal fun EmergencyReadiness.labelRes(): Int = when (this) {
    EmergencyReadiness.NOT_SET_UP -> R.string.emergency_status_not_set_up
    EmergencyReadiness.OFF -> R.string.emergency_status_off
    EmergencyReadiness.FINISH_SETUP -> R.string.emergency_status_finish_setup
    EmergencyReadiness.ACTION_REQUIRED_SMS -> R.string.emergency_status_action_sms
    EmergencyReadiness.ACTION_REQUIRED_SIM -> R.string.emergency_status_action_sim
    EmergencyReadiness.ACTION_REQUIRED_SMS_UNAVAILABLE -> R.string.emergency_status_action_sms_unavailable
    EmergencyReadiness.ACTION_REQUIRED_NOTIFICATIONS -> R.string.emergency_status_action_notifications
    EmergencyReadiness.ACTION_REQUIRED_ALARMS -> R.string.emergency_status_action_alarms
    EmergencyReadiness.MANUAL_SOS -> R.string.emergency_status_manual_sos
    EmergencyReadiness.CONFIRM_EACH -> R.string.emergency_status_confirm_each
    EmergencyReadiness.CONFIGURED_FINISH_SETUP -> R.string.emergency_status_configured_finish_setup
    EmergencyReadiness.AUTOMATIC_READY -> R.string.emergency_status_automatic_ready
    EmergencyReadiness.REVIEW_SETTINGS -> R.string.emergency_status_review_settings
}

internal fun emergencyPhaseRes(phase: String): Int = when (phase) {
    EmergencyPhase.DETECTED -> R.string.emergency_phase_detected
    EmergencyPhase.CHECKING -> R.string.emergency_phase_checking
    EmergencyPhase.COUNTDOWN -> R.string.emergency_phase_countdown
    EmergencyPhase.MANUAL_ONLY -> R.string.emergency_delivery_label_manual_only
    EmergencyPhase.SUBMITTING -> R.string.emergency_delivery_label_submitting
    EmergencyPhase.SUBMITTED -> R.string.emergency_delivery_label_submitted
    EmergencyPhase.SENT -> R.string.emergency_delivery_label_sent
    EmergencyPhase.DELIVERED -> R.string.emergency_phase_delivered
    EmergencyPhase.FAILED -> R.string.emergency_delivery_label_failed
    EmergencyPhase.PARTIAL -> R.string.emergency_delivery_label_partial
    EmergencyPhase.UNKNOWN -> R.string.emergency_delivery_label_unknown
    EmergencyPhase.CHECK_DELIVERY -> R.string.emergency_delivery_label_unknown
    EmergencyPhase.CANCELLED -> R.string.emergency_phase_cancelled
    EmergencyPhase.EXPIRED -> R.string.emergency_phase_expired
    EmergencyPhase.UNAVAILABLE -> R.string.emergency_phase_unavailable
    EmergencyPhase.REPLACED_BY_SOS -> R.string.emergency_phase_replaced_by_sos
    EmergencyPhase.TOO_LATE -> R.string.emergency_phase_too_late
    EmergencyPhase.PRACTICE_COMPLETE -> R.string.emergency_phase_practice_complete
    EmergencyPhase.REVIEW_CONTACTS -> R.string.emergency_phase_review_contacts
    EmergencyPhase.FINISH_SETUP -> R.string.emergency_phase_finish_setup
    EmergencyPhase.NO_ACTIVE_CONTACTS -> R.string.emergency_phase_no_active
    EmergencyPhase.ALREADY_REQUESTED -> R.string.emergency_phase_already_requested
    EmergencyPhase.CONFIRM_ON_PHONE -> R.string.emergency_phase_confirm_on_phone
    EmergencyPhase.WAITING_FOR_SETTINGS -> R.string.emergency_phase_waiting_settings
    EmergencyPhase.OFF -> R.string.emergency_phase_off
    else -> R.string.emergency_phase_unavailable
}

private fun originLabelRes(origin: String): Int = when (origin) {
    EmergencyOrigin.PHONE -> R.string.emergency_origin_phone
    EmergencyOrigin.WATCH -> R.string.emergency_origin_watch
    EmergencyOrigin.LOCATION_UPDATE -> R.string.emergency_origin_location_update
    else -> R.string.emergency_origin_health_alert
}

private fun deliveryStatusText(context: android.content.Context, state: String): String = when {
    state == DeliveryState.SUBMITTED -> context.getString(R.string.emergency_delivery_label_submitted)
    state == DeliveryState.DELIVERED -> context.getString(R.string.emergency_delivery_delivered)
    state == DeliveryState.SENT -> context.getString(R.string.emergency_delivery_label_sent)
    state == DeliveryState.FAILED -> context.getString(R.string.emergency_delivery_label_failed)
    state == DeliveryState.FAILED_RADIO_OFF -> context.getString(R.string.emergency_delivery_failed_radio_off)
    state == DeliveryState.FAILED_NO_SERVICE -> context.getString(R.string.emergency_delivery_failed_no_service)
    state == DeliveryState.FAILED_LIMIT_EXCEEDED -> context.getString(R.string.emergency_delivery_failed_limit)
    state == DeliveryState.FAILED_NUMBER_BLOCKED -> context.getString(R.string.emergency_delivery_failed_blocked)
    state.startsWith(DeliveryState.FAILED_CODE_PREFIX) ->
        context.getString(R.string.emergency_delivery_failed_code, state.removePrefix(DeliveryState.FAILED_CODE_PREFIX))
    state.startsWith("Failed · ") -> state
    else -> context.getString(R.string.emergency_delivery_label_unknown)
}

private fun smsLangLabelRes(code: String): Int = when (code) {
    SMS_LANG_EN -> R.string.emergency_sms_lang_en
    SMS_LANG_ZH_CN -> R.string.emergency_sms_lang_zh_cn
    else -> R.string.emergency_sms_lang_auto
}

private fun SmsStyle.labelRes(): Int = when (this) {
    SmsStyle.Essential -> R.string.emergency_style_essential
    SmsStyle.Standard -> R.string.emergency_style_standard
    SmsStyle.Detailed -> R.string.emergency_style_detailed
}

private fun SmsStyle.descRes(): Int = when (this) {
    SmsStyle.Essential -> R.string.emergency_style_essential_desc
    SmsStyle.Standard -> R.string.emergency_style_standard_desc
    SmsStyle.Detailed -> R.string.emergency_style_detailed_desc
}

@Composable
private fun Panel(body: @Composable ColumnScope.() -> Unit) {
    val c = HeartlineTheme.colors
    Surface(
        Modifier.fillMaxWidth(),
        RoundedCornerShape(24.dp),
        color = c.surface,
        contentColor = c.onBackground,
        shadowElevation = if (c.isDark) 0.dp else 3.dp,
    ) {
        Column(
            Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            content = body,
        )
    }
}

@Composable
private fun Option(label: String, on: Boolean, change: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable { change(!on) }.heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f))
        Checkbox(on, { change(it) })
    }
}

@Composable
private fun Heading(label: String) = Text(label, style = MaterialTheme.typography.titleMedium)

@Composable
private fun Entry(title: String, value: String, update: (String) -> Unit) {
    OutlinedTextField(
        value,
        { update(it.take(160)) },
        Modifier.fillMaxWidth(),
        label = { Text(title) },
        singleLine = true,
        shape = RoundedCornerShape(16.dp),
    )
}

@Composable
private fun FieldsEditor(
    f: Fields,
    smsLanguage: String,
    recipient: String = "",
    change: (Fields) -> Unit,
) {
    val context = LocalContext.current
    val grant = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {}
    fun location(next: Fields) {
        if (next.needsLocation && !context.allowed(Manifest.permission.ACCESS_FINE_LOCATION)) {
            grant.launch(
                arrayOf(
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                ),
            )
        }
        change(if (next.needsLocation) next else next.copy(followUp = false))
    }
    Panel {
        Heading(stringResource(R.string.emergency_style_heading))
        SmsStyle.entries.forEach { style ->
            Row(
                Modifier.fillMaxWidth().clickable { change(f.copy(style = style)) },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(style == f.style, { change(f.copy(style = style)) })
                Text(stringResource(style.labelRes()))
            }
        }
        Text(stringResource(f.style.descRes()))
        Heading(stringResource(R.string.emergency_contents_title))
        Text(stringResource(R.string.emergency_contents_privacy))
        Option(stringResource(R.string.emergency_detail_name), f.name) { change(f.copy(name = it)) }
        Option(stringResource(R.string.emergency_detail_age), f.age) { change(f.copy(age = it)) }
        Option(stringResource(R.string.emergency_detail_time), f.time) { change(f.copy(time = it)) }
        Option(stringResource(R.string.emergency_detail_type), f.type) { change(f.copy(type = it)) }
        Option(stringResource(R.string.emergency_detail_value), f.value) { change(f.copy(value = it)) }
        Option(stringResource(R.string.emergency_detail_assessment), f.assessment) { change(f.copy(assessment = it)) }
        Text(stringResource(R.string.emergency_location_note))
        Option(stringResource(R.string.emergency_detail_coordinates), f.location) { location(f.copy(location = it)) }
        Option(stringResource(R.string.emergency_detail_map_link), f.link) { location(f.copy(link = it)) }
        if (BuildConfig.DIRECT_SMS && f.needsLocation) {
            Option(stringResource(R.string.emergency_detail_follow_up), f.followUp) {
                change(f.copy(followUp = it))
            }
        }
        Entry(stringResource(R.string.emergency_detail_note), f.note) { change(f.copy(note = it)) }
    }
    Panel {
        var previewLang by rememberSaveable(smsLanguage) { mutableStateOf(smsLanguage) }
        var pickPreviewLang by remember { mutableStateOf(false) }
        Heading(stringResource(R.string.emergency_preview_heading, stringResource(smsLangLabelRes(previewLang))))
        if (recipient.isNotBlank()) {
            Text(stringResource(R.string.emergency_preview_for, recipient))
        } else {
            TextButton({ pickPreviewLang = true }) {
                Text(stringResource(R.string.emergency_field_sms_language) + " · " + stringResource(smsLangLabelRes(previewLang)))
            }
            if (pickPreviewLang) {
                val options = listOf(SMS_LANG_AUTO, SMS_LANG_EN, SMS_LANG_ZH_CN).map { code ->
                    stringResource(smsLangLabelRes(code)) to code
                }
                ChoiceDialog(
                    title = stringResource(R.string.emergency_field_sms_language),
                    options = options,
                    selected = previewLang,
                    onDismiss = { pickPreviewLang = false },
                    onSelect = { previewLang = it },
                )
            }
        }
        var selection by rememberSaveable { mutableIntStateOf(0) }
        val choices = Trigger.entries.map { stringResource(it.labelRes()) } +
            if (BuildConfig.DIRECT_SMS) listOf(stringResource(R.string.emergency_preview_improved_location)) else emptyList()
        var menu by remember { mutableStateOf(false) }
        Box {
            TonalPillButton(choices[selection.coerceIn(choices.indices)], { menu = true })
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                choices.forEachIndexed { index, title ->
                    DropdownMenuItem(
                        text = { Text(title) },
                        onClick = {
                            selection = index
                            menu = false
                        },
                    )
                }
            }
        }
        val kind = Trigger.entries.getOrNull(selection)
        val value = when (kind) {
            Trigger.HIGH -> "142 bpm"
            Trigger.LOW -> "42 bpm"
            Trigger.OXYGEN -> "88%"
            Trigger.PRESSURE -> "185/115 mmHg"
            else -> ""
        }
        val sampleName = stringResource(R.string.emergency_sample_name)
        val sample = remember(f, previewLang, sampleName, kind, value, context.resources.configuration) {
            formatEmergencyMessage(
                copy = context.resolveSmsCopy(previewLang),
                contact = Contact(smsLanguage = previewLang),
                defaults = f,
                signals = listOf(Signal(kind ?: Trigger.SOS, value)),
                at = System.currentTimeMillis(),
                name = sampleName,
                age = 32,
                point = Point("0.0,0.0", System.currentTimeMillis(), 12),
                automatic = BuildConfig.DIRECT_SMS && (kind == null || kind in Trigger.entries.take(4)),
                update = BuildConfig.DIRECT_SMS && kind == null,
            )
        }
        Text(stringResource(R.string.emergency_preview_disclaimer))
        Text(sample)
        val parts = remember(sample) { smsParts(sample).size }
        Text(stringResource(R.string.emergency_sample_parts, parts))
    }
}

private val emergencyUiJson = Json { ignoreUnknownKeys = true }

private val contactSaver = Saver<Contact, String>(
    save = { emergencyUiJson.encodeToString(it) },
    restore = { emergencyUiJson.decodeFromString<Contact>(it) },
)

private val fieldsSaver = Saver<Fields, String>(
    save = { emergencyUiJson.encodeToString(it) },
    restore = { emergencyUiJson.decodeFromString<Fields>(it) },
)

@Composable
private fun EditContact(
    person: Contact,
    p: Protection,
    onDirty: (Boolean) -> Unit,
    done: (Protection) -> Unit,
) {
    val ctx = LocalContext.current
    var a by rememberSaveable(person.id, stateSaver = contactSaver) { mutableStateOf(person) }
    SideEffect { onDirty(a != person) }
    var pickerError by remember { mutableStateOf(false) }
    var region by rememberSaveable { mutableStateOf(Locale.getDefault().country) }
    var consent by rememberSaveable(person.id) { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var pickLang by remember { mutableStateOf(false) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode != android.app.Activity.RESULT_OK) return@rememberLauncherForActivityResult
        result.data?.data?.let { uri ->
            pickerError = true
            runCatching {
                ctx.contentResolver
                    .query(uri, arrayOf(Phone.DISPLAY_NAME, Phone.NUMBER), null, null, null)
                    ?.use {
                        if (it.moveToFirst()) {
                            val picked = normalizeDigits(it.getString(1).orEmpty())
                            if (picked.isNotBlank()) {
                                consent = false
                                a = a.copy(
                                    name = it.getString(0).orEmpty(),
                                    number = picked,
                                )
                                pickerError = false
                            }
                        }
                    }
            }.onFailure {
                HLog.w("Heartline/Emergency", "Contact picker failed: ${it.javaClass.simpleName}")
            }
        }
    }
    val digits = normalizeDigits(a.number).trim().removePrefix("tel:").let {
        if (it.startsWith("00")) "+" + it.drop(2) else it
    }
    val number = if (digits.startsWith("+")) {
        PhoneNumberUtils.normalizeNumber(digits)
    } else {
        runCatching { PhoneNumberUtils.formatNumberToE164(digits, region) }.getOrNull().orEmpty()
    }
    val rawValid = digits.matches(Regex("[+]?[0-9 ()-]+"))
    val duplicate = p.contacts.any { it.id != a.id && it.number == number }
    val valid = rawValid &&
        number.matches(Regex("[+][1-9][0-9]{7,14}")) &&
        (!number.startsWith("+98") || number.matches(Regex("[+]989[0-9]{9}"))) &&
        !number.startsWith("+1900") &&
        !number.startsWith("+449") &&
        !number.startsWith("+979") &&
        !duplicate
    Panel {
        TonalPillButton(
            stringResource(R.string.emergency_pick_contact),
            { runCatching { pick.launch(Intent(Intent.ACTION_PICK, Phone.CONTENT_URI)) }.onFailure { pickerError = true } },
        )
        if (pickerError) {
            Text(stringResource(R.string.emergency_pick_contact_error))
        }
        Entry(stringResource(R.string.emergency_field_name), a.name) { a = a.copy(name = it) }
        Entry(stringResource(R.string.emergency_field_number), a.number) {
            consent = false
            a = a.copy(number = normalizeDigits(it))
        }
        if (!digits.startsWith("+") && digits.isNotBlank()) {
            Entry(stringResource(R.string.emergency_field_region), region) {
                consent = false
                region = it.uppercase(Locale.ROOT).filter(Char::isLetter).take(2)
            }
            if (valid) Text(stringResource(R.string.emergency_field_sms_destination, number))
        }
        if (!valid && a.number.isNotBlank()) {
            Text(
                stringResource(
                    if (duplicate) R.string.emergency_field_number_duplicate else R.string.emergency_field_number_error,
                ),
            )
        }
        Entry(stringResource(R.string.emergency_field_relation), a.relation) { a = a.copy(relation = it) }
        Option(stringResource(R.string.emergency_field_active), a.active) { a = a.copy(active = it) }
        CardRow(
            title = stringResource(R.string.emergency_field_sms_language),
            subtitle = stringResource(smsLangLabelRes(a.smsLanguage)),
            onClick = { pickLang = true },
        )
        Option(stringResource(R.string.emergency_field_use_shared), a.fields == null) {
            a = a.copy(fields = if (it) null else p.defaults)
        }
    }
    if (pickLang) {
        val options = listOf(SMS_LANG_AUTO, SMS_LANG_EN, SMS_LANG_ZH_CN).map { code ->
            stringResource(smsLangLabelRes(code)) to code
        }
        ChoiceDialog(
            title = stringResource(R.string.emergency_field_sms_language),
            options = options,
            selected = a.smsLanguage,
            onDismiss = { pickLang = false },
            onSelect = { a = a.copy(smsLanguage = it) },
        )
    }
    a.fields?.let { FieldsEditor(it, a.smsLanguage, a.name) { x -> a = a.copy(fields = x) } }
    Option(stringResource(R.string.emergency_field_consent), consent) { consent = it }
    when {
        a.name.isBlank() -> Text(stringResource(R.string.emergency_hint_enter_name))
        a.number.isBlank() -> Text(stringResource(R.string.emergency_hint_enter_number))
        valid && !consent -> Text(stringResource(R.string.emergency_hint_confirm_consent))
    }
    val others = p.contacts.filterNot { it.id == person.id }
    PillButton(
        stringResource(R.string.emergency_save_contact),
        { done(p.copy(contacts = others + a.copy(number = number, name = a.name.trim()))) },
        enabled = valid && consent && a.name.isNotBlank(),
    )
    if (person in p.contacts) {
        TonalPillButton(
            stringResource(if (deleting) R.string.emergency_confirm_remove else R.string.emergency_remove_contact),
            { if (deleting) done(p.copy(contacts = others)) else deleting = true },
        )
    }
}

@Composable
internal fun ActivityLog(
    events: List<EmergencyEpisode>,
    receipts: List<EmergencyReceipt>,
    p: Protection,
    select: (EmergencyEpisode) -> Unit,
) {
    val ctx = LocalContext.current
    val c = HeartlineTheme.colors
    if (events.isEmpty()) Text(stringResource(R.string.emergency_activity_empty))
    val removedLabel = stringResource(R.string.emergency_contact_removed)
    val unavailableLabel = stringResource(R.string.emergency_details_unavailable)
    for (e in events) {
        Panel {
            Heading(
                if (e.origin == EmergencyOrigin.LOCATION_UPDATE) {
                    stringResource(R.string.emergency_origin_location_update)
                } else {
                    e.signals.joinToString {
                        ctx.getString(it.kind.labelRes()) + if (it.value.isNotBlank()) " ${it.value}" else ""
                    }.ifBlank { unavailableLabel }
                },
            )
            Text(DateFormat.getDateTimeInstance().format(Date(e.at)))
            Text(
                stringResource(
                    R.string.emergency_activity_meta,
                    stringResource(originLabelRes(e.origin)),
                    stringResource(emergencyPhaseRes(e.phase)),
                ),
                color = when (e.phase) {
                    EmergencyPhase.FAILED,
                    EmergencyPhase.PARTIAL,
                    EmergencyPhase.UNKNOWN,
                    EmergencyPhase.MANUAL_ONLY,
                    EmergencyPhase.EXPIRED,
                    EmergencyPhase.WAITING_FOR_SETTINGS,
                    -> c.statusWarn
                    EmergencyPhase.DELIVERED -> c.statusNormal
                    else -> c.onSurfaceVariant
                },
            )
            receipts
                .filter { it.event == e.id }
                .groupBy { it.person }
                .forEach { (id, parts) ->
                    val person = p.contacts.find { it.id == id }?.name ?: removedLabel
                    val summary = parts.firstOrNull { it.isFailed() }?.status ?: combinedStatus(parts)
                    val state = deliveryStatusText(ctx, summary)
                    Text(
                        stringResource(R.string.emergency_receipt_row, person, state),
                        color = if (parts.any { it.isFailed() }) c.statusWarn else c.onBackground,
                    )
                }
            if (
                e.phase == EmergencyPhase.MANUAL_ONLY &&
                e.revision == p.revision &&
                e.canDraft()
            ) {
                TonalPillButton(stringResource(R.string.emergency_action_prepare_individual), { select(e) })
            }
        }
    }
}

@Composable
internal fun EmergencyMenu(
    p: Protection,
    stateLabel: String,
    actionRequired: Boolean,
    shortcut: Boolean,
    toggleShortcut: (Boolean) -> Unit,
    onToggleEnabled: () -> Unit,
    open: (EmergencyPage) -> Unit,
) {
    val c = HeartlineTheme.colors

    @Composable
    fun destination(
        page: EmergencyPage,
        labelRes: Int,
        icon: ImageVector,
        note: String? = null,
        divider: Boolean = true,
    ) {
        CardRow(
            stringResource(labelRes),
            subtitle = note,
            leading = { IconBadge(icon, c.primary) },
            trailing = {
                Icon(
                    Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                    contentDescription = null,
                    tint = c.onSurfaceVariant,
                )
            },
            showDivider = divider,
            onClick = { open(page) },
        )
    }
    Panel {
        Illustration(Scene.SHIELD, 92)
        Text(stateLabel, style = MaterialTheme.typography.titleLarge, color = if (actionRequired) c.statusWarn else c.onBackground)
        Text(
            stringResource(R.string.emergency_disclaimer),
            style = MaterialTheme.typography.bodySmall,
            color = c.onSurfaceVariant,
        )
        if (actionRequired) {
            TonalPillButton(stringResource(R.string.emergency_review_sim_permissions), { open(EmergencyPage.DELIVERY) })
        }
        if (p.ready) {
            val ctx = LocalContext.current
            val direct = ctx.direct(p)
            val confirmEach = stringResource(R.string.emergency_check_confirm_each)
            val checks = buildList {
                add(Triple(stringResource(if (direct) R.string.emergency_check_direct_sms else R.string.emergency_check_confirm_each), direct, !direct))
                add(Triple(stringResource(R.string.emergency_check_notifications), ctx.alertable(), false))
                if (BuildConfig.DIRECT_SMS) {
                    add(Triple(stringResource(R.string.emergency_check_auto_countdown), p.triggers.isNotEmpty() && ctx.automatic(p), false))
                }
            }
            checks.forEach { (label, ok, neutral) ->
                Text(
                    when {
                        ok -> "✓  $label"
                        neutral -> confirmEach
                        else -> stringResource(R.string.emergency_check_off, label)
                    },
                    color = if (ok) c.statusNormal else c.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        if (p.active.isNotEmpty()) {
            SwitchRow(stringResource(R.string.emergency_enable_requests), p.enabled, { onToggleEnabled() })
        }
    }
    RoundedCard(contentPadding = 0.dp) {
        destination(
            EmergencyPage.CONTACTS,
            R.string.emergency_page_contacts,
            Icons.Rounded.Group,
            stringResource(R.string.emergency_contacts_count, p.active.size, p.contacts.size),
        )
        destination(
            EmergencyPage.AUTOMATIC,
            R.string.emergency_page_automatic,
            Icons.Rounded.NotificationsActive,
            stringResource(R.string.emergency_triggers_count, p.triggers.size),
        )
        destination(
            EmergencyPage.CONTENTS,
            R.string.emergency_page_contents,
            Icons.AutoMirrored.Rounded.Message,
        )
        destination(
            EmergencyPage.LOCATION,
            R.string.emergency_page_location,
            Icons.Rounded.Security,
            stringResource(R.string.emergency_location_test_subtitle),
        )
        destination(
            EmergencyPage.DELIVERY,
            R.string.emergency_page_delivery,
            Icons.Rounded.Security,
            divider = false,
        )
    }
    RoundedCard(contentPadding = 0.dp) {
        destination(EmergencyPage.PRACTICE, R.string.emergency_page_practice, Icons.Rounded.School)
        destination(EmergencyPage.ACTIVITY, R.string.emergency_page_activity, Icons.Rounded.History)
        SwitchRow(stringResource(R.string.emergency_shortcut_home), shortcut, toggleShortcut)
    }
}

@Composable
private fun EmergencyScreen(
    vm: EmergencyViewModel,
    initialPractice: Boolean,
    initialDelivery: Boolean,
    initialHistory: Boolean,
    eventId: String?,
    finish: () -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val c = HeartlineTheme.colors
    var config by remember { mutableStateOf<Protection?>(null) }
    var status by remember { mutableStateOf("") }
    var loadFailure by remember { mutableStateOf<Int?>(null) }
    var page by rememberSaveable {
        mutableStateOf(
            when {
                initialHistory -> EmergencyPage.ACTIVITY
                initialPractice -> EmergencyPage.PRACTICE
                initialDelivery -> EmergencyPage.DELIVERY
                else -> EmergencyPage.HUB
            },
        )
    }
    val pages = rememberSaveableStateHolder()
    var dirty by rememberSaveable { mutableStateOf(false) }
    var discard by rememberSaveable { mutableStateOf(false) }
    var editSession by rememberSaveable { mutableIntStateOf(0) }
    var editor by rememberSaveable(stateSaver = contactSaver) { mutableStateOf(Contact()) }
    var defaults by rememberSaveable(stateSaver = fieldsSaver) { mutableStateOf(Fields()) }
    var wasPracticing by remember { mutableStateOf(false) }
    var confirmingId by remember { mutableStateOf<String?>(null) }
    val practice by vm.practice.collectAsState()
    val simulation = practice?.due ?: 0L
    val practiceDoneMsg = stringResource(R.string.emergency_practice_complete_status)
    LaunchedEffect(practice) {
        if (practice != null) {
            wasPracticing = true
        } else if (wasPracticing) {
            wasPracticing = false
            status = practiceDoneMsg
        }
    }
    var confirm by remember { mutableStateOf<Trigger?>(null) }
    var manual by remember { mutableStateOf<EmergencyEpisode?>(null) }
    val shortcut by vm.shortcut.collectAsStateWithLifecycle()
    var readiness by remember { mutableStateOf<EmergencyReadiness?>(null) }
    var busy by remember { mutableStateOf(false) }
    val preciseLocationDeniedMsg = stringResource(R.string.emergency_precise_location_denied)
    var smsRequested by rememberSaveable { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    val preciseRequest = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        status = if (result[Manifest.permission.ACCESS_FINE_LOCATION] == true) "" else preciseLocationDeniedMsg
        revision++
    }
    val events by remember(vm) { vm.history }.collectAsState(emptyList())
    val view = LocalView.current
    var lastEventKey by rememberSaveable { mutableStateOf<String?>(null) }
    val latestEvent = events.firstOrNull()
    LaunchedEffect(latestEvent?.id, latestEvent?.phase) {
        val current = latestEvent ?: return@LaunchedEffect
        val key = "${current.id}:${current.phase}"
        if (key == lastEventKey) return@LaunchedEffect
        val previous = lastEventKey
        lastEventKey = key
        if (previous == null) return@LaunchedEffect
        if (System.currentTimeMillis() - current.at !in 0L..120_000L) return@LaunchedEffect
        val feedback = when (current.phase) {
            EmergencyPhase.COUNTDOWN -> HapticFeedbackConstants.LONG_PRESS
            EmergencyPhase.CANCELLED -> HapticFeedbackConstants.VIRTUAL_KEY
            EmergencyPhase.FAILED, EmergencyPhase.PARTIAL -> if (Build.VERSION.SDK_INT >= 30) {
                HapticFeedbackConstants.REJECT
            } else {
                HapticFeedbackConstants.LONG_PRESS
            }
            else -> return@LaunchedEffect
        }
        view.performHapticFeedback(feedback)
    }
    val receipts by remember(vm) { vm.receipts }.collectAsState(emptyList())
    val pending = events.find { it.phase == EmergencyPhase.COUNTDOWN }
    val permissionNotGrantedMsg = stringResource(R.string.emergency_permission_not_granted)
    val contactsSavedEnableHint = stringResource(R.string.emergency_contacts_saved_enable_hint)
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        HLog.i("Heartline/Emergency", "Permission result granted=$granted")
        status = if (granted) "" else permissionNotGrantedMsg
        revision++
    }
    LifecycleResumeEffect(Unit) {
        vm.setReviewing(true)
        revision++
        onPauseOrDispose { vm.setReviewing(false) }
    }
    val saveConflictMsg = stringResource(R.string.emergency_err_save_conflict)
    val savePendingMsg = stringResource(R.string.emergency_err_save_pending)
    val submitError = stringResource(R.string.emergency_error_submit)
    val openSettingsHint = stringResource(R.string.emergency_open_settings_hint)
    val noSmsAppMsg = stringResource(R.string.emergency_no_sms_app)
    val messageUnavailableMsg = stringResource(R.string.emergency_err_message_unavailable)
    val unavailableDetailsLabel = stringResource(R.string.emergency_details_unavailable)
    LaunchedEffect(revision, busy) {
        if (busy) return@LaunchedEffect
        loadFailure = null
        try {
            val loaded = vm.loadConfig()
            config = loaded
            if (page != EmergencyPage.CONTENTS) defaults = loaded.defaults
            readiness = try {
                vm.computeReadiness(loaded)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                EmergencyReadiness.REVIEW_SETTINGS
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            loadFailure = contactFailureRes(failure)
            config = null
        }
    }
    var openedEvent by rememberSaveable { mutableStateOf(false) }
    val focused = eventId
    LaunchedEffect(eventId, config, events) {
        val selected = events.find { it.id == eventId }
        val loaded = config
        if (!openedEvent && selected != null && loaded != null) {
            openedEvent = true
            page = EmergencyPage.ACTIVITY
        }
    }
    fun save(next: Protection) {
        if (busy) return
        busy = true
        val savedFromContact = page == EmergencyPage.CONTACT
        scope.launch {
            runCatching { vm.save(next) }
                .onSuccess {
                    config = it
                    defaults = it.defaults
                    dirty = false
                    readiness = try {
                        vm.computeReadiness(it)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        EmergencyReadiness.REVIEW_SETTINGS
                    }
                    if (savedFromContact) editor = Contact()
                    page = when (page) {
                        EmergencyPage.CONTACT -> EmergencyPage.CONTACTS
                        EmergencyPage.CONTENTS -> EmergencyPage.HUB
                        else -> page
                    }
                    status = if (savedFromContact && !it.enabled && it.active.isNotEmpty()) {
                        contactsSavedEnableHint
                    } else {
                        ""
                    }
                }
                .onFailure {
                    if (it is CancellationException) throw it
                    HLog.w("Heartline/Emergency", "Save failed: ${it.javaClass.simpleName}")
                    status = when (it) {
                        is IllegalArgumentException -> saveConflictMsg
                        is IllegalStateException -> savePendingMsg
                        else -> ctx.getString(contactFailureRes(it))
                    }
                }
            busy = false
        }
    }
    fun back(force: Boolean = false) {
        when {
            pending != null -> finish()
            busy -> return
            simulation > 0L -> vm.finishPractice(practice?.id)
            manual != null -> manual = null
            !force && ((page == EmergencyPage.CONTACT && dirty) || (page == EmergencyPage.CONTENTS && defaults != config?.defaults)) -> {
                discard = true
            }
            initialPractice && page == EmergencyPage.PRACTICE -> finish()
            initialDelivery && page == EmergencyPage.DELIVERY -> finish()
            (initialHistory || focused != null) && page == EmergencyPage.ACTIVITY -> finish()
            page != EmergencyPage.HUB -> {
                if (page == EmergencyPage.CONTACT) editor = Contact()
                status = ""
                page = page.parent
            }
            else -> finish()
        }
    }
    BackHandler { back() }
    if (discard && pending == null) {
        AlertDialog(
            onDismissRequest = { discard = false },
            title = { Text(stringResource(R.string.emergency_discard_title)) },
            confirmButton = {
                TextButton({
                    discard = false
                    dirty = false
                    back(force = true)
                }) {
                    Text(stringResource(R.string.emergency_discard_confirm))
                }
            },
            dismissButton = {
                TextButton({ discard = false }) {
                    Text(stringResource(R.string.emergency_discard_keep))
                }
            },
        )
    }
    if (page == EmergencyPage.EXPLORE && pending == null) {
        BackHandler { page = page.parent }
        ExploreHeartline { page = EmergencyPage.PRACTICE }
        return
    }
    if (pending != null || simulation > 0L) {
        Dialog(onDismissRequest = { if (pending == null) vm.finishPractice(practice?.id) }) {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (pending != null) {
                    val locStatus by vm.locationStatus.collectAsStateWithLifecycle()
                    val locText = when (val s = locStatus) {
                        EmergencyLocationStatus.Unavailable -> stringResource(R.string.emergency_loc_status_unavailable)
                        EmergencyLocationStatus.SearchingPhone -> stringResource(R.string.emergency_loc_status_searching)
                        is EmergencyLocationStatus.PhoneFix -> stringResource(
                            R.string.emergency_loc_status_phone_fix,
                            s.accuracy,
                            stringResource(s.quality.labelRes()),
                        )
                        is EmergencyLocationStatus.WatchFix -> stringResource(R.string.emergency_loc_status_watch_fix, s.accuracy)
                        EmergencyLocationStatus.WatchOff -> stringResource(R.string.emergency_loc_status_watch_off)
                        null -> null
                    }
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
                        Countdown(
                            pending.signals.joinToString {
                                ctx.getString(it.kind.labelRes()) + if (it.value.isNotBlank()) " ${it.value}" else ""
                            }.ifBlank { unavailableDetailsLabel },
                            pending.due,
                            simulation = false,
                            cancel = { scope.launch { vm.cancel(pending.id) } },
                            send = {
                                confirmingId = pending.id
                                confirm = Trigger.SOS
                            },
                            location = locText,
                        )
                    }
                } else {
                    val practiceId = practice?.id ?: return@Column
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
                        Countdown(
                            "",
                            simulation,
                            simulation = true,
                            cancel = { vm.finishPractice(practiceId) },
                            send = {},
                        )
                    }
                }
            }
        }
    }
    val pageTitle = stringResource(
        when (page) {
            EmergencyPage.HUB -> R.string.emergency_title
            EmergencyPage.CONTACTS -> R.string.emergency_page_contacts
            EmergencyPage.CONTACT -> R.string.emergency_page_contact
            EmergencyPage.AUTOMATIC -> R.string.emergency_page_automatic
            EmergencyPage.CONTENTS -> R.string.emergency_page_contents
            EmergencyPage.DELIVERY -> R.string.emergency_page_delivery
            EmergencyPage.LOCATION -> R.string.emergency_page_location
            EmergencyPage.PRACTICE -> R.string.emergency_page_practice
            EmergencyPage.ACTIVITY -> R.string.emergency_page_activity
            EmergencyPage.EXPLORE -> R.string.emergency_page_explore
        },
    )
    Surface(Modifier.fillMaxSize(), color = c.background, contentColor = c.onBackground) {
        Column(Modifier.safeDrawingPadding().imePadding().padding(horizontal = 20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton({ back() }) {
                    Icon(Icons.AutoMirrored.Rounded.ArrowBack, stringResource(R.string.action_back))
                }
                Heading(pageTitle)
            }
            Box(Modifier.fillMaxWidth().height(4.dp)) {
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            val reduced = LocalReduceMotion.current
            AnimatedContent(
                targetState = page,
                transitionSpec = {
                    if (reduced) {
                        (EnterTransition.None togetherWith ExitTransition.None).using(null)
                    } else {
                        val forward = initialState == EmergencyPage.HUB || targetState == EmergencyPage.CONTACT
                        val direction = if (forward) {
                            AnimatedContentTransitionScope.SlideDirection.Start
                        } else {
                            AnimatedContentTransitionScope.SlideDirection.End
                        }
                        (slideIntoContainer(direction, tween(220)) { it / 5 } + fadeIn(tween(180))) togetherWith fadeOut(tween(120))
                    }
                },
                label = "Emergency page",
            ) { screen ->
                val stateKey = when {
                    manual != null -> "composer-$screen"
                    screen == EmergencyPage.CONTACT -> "editor-$editSession"
                    else -> "screen-$screen"
                }
                DisposableEffect(stateKey) {
                    onDispose { if (screen == EmergencyPage.CONTACT) pages.removeState(stateKey) }
                }
                pages.SaveableStateProvider(stateKey) {
                    Column(
                        Modifier.verticalScroll(rememberScrollState()).padding(vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        if (status.isNotBlank()) Text(status, color = c.onSurfaceVariant)
                        val p = config
                        if (p == null) {
                            val reason = loadFailure
                            if (reason == null) {
                                LinearProgressIndicator(Modifier.fillMaxWidth())
                            } else {
                                Panel {
                                    Heading(stringResource(R.string.emergency_unavailable_heading))
                                    Text(stringResource(reason))
                                    TonalPillButton(stringResource(R.string.emergency_action_retry), onClick = { revision++ })
                                }
                            }
                            return@Column
                        }
                        val direct = ctx.direct(p)
                        val auto = ctx.automatic(p)
                        val needsLocation = p.locationSelected()
                        val last = events.firstOrNull {
                            it.phase in deliveryPhases &&
                                it.canPrepare()
                        }
                        when {
                            manual != null -> {
                                val ep = manual!!
                                if (ep.revision != p.revision || !p.ready || !ep.canDraft() || ep !in events) {
                                    Text(stringResource(R.string.emergency_request_changed))
                                    return@Column
                                }
                                Panel {
                                    Heading(stringResource(R.string.emergency_manual_draft_title))
                                    Text(stringResource(R.string.emergency_manual_draft_body))
                                    for (person in p.active) {
                                        TonalPillButton(
                                            stringResource(R.string.emergency_open_sms_app, person.name),
                                            onClick = {
                                                scope.launch {
                                                    val point = if (!ep.isTest() && (person.fields ?: p.defaults).needsLocation) {
                                                        vm.acquireLocation()
                                                    } else {
                                                        null
                                                    }
                                                    val body = try {
                                                        check(vm.verifyEpisodeCurrent(ep))
                                                        vm.previewText(ep, p, person, point)
                                                    } catch (error: Exception) {
                                                        if (error is CancellationException) throw error
                                                        status = messageUnavailableMsg
                                                        return@launch
                                                    }
                                                    val smsIntent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(person.number)}"))
                                                        .putExtra("sms_body", body)
                                                    runCatching { ctx.startActivity(smsIntent) }
                                                        .onFailure { status = noSmsAppMsg }
                                                }
                                            },
                                        )
                                    }
                                }
                            }
                            screen == EmergencyPage.HUB -> {
                                val stateText = stringResource(
                                    readiness?.labelRes() ?: R.string.emergency_status_checking,
                                )
                                EmergencyMenu(
                                    p = p,
                                    stateLabel = stateText,
                                    actionRequired = readiness?.isActionRequired == true,
                                    shortcut = shortcut,
                                    toggleShortcut = vm::setShortcut,
                                    onToggleEnabled = { save(p.copy(enabled = !p.enabled)) },
                                    open = { target ->
                                        defaults = p.defaults
                                        status = ""
                                        page = target
                                    },
                                )
                                if (p.ready) {
                                    RequestButton {
                                        confirmingId = null
                                        confirm = Trigger.SOS
                                    }
                                    if (
                                        last != null &&
                                        direct &&
                                        last.revision == p.revision &&
                                        receipts.filter { it.event == last.id }
                                            .groupBy { it.person }
                                            .values
                                            .any { combinedStatus(it) in listOf(DeliveryState.SENT, DeliveryState.DELIVERED) }
                                    ) {
                                        TonalPillButton(
                                            stringResource(R.string.emergency_action_send_safe),
                                            onClick = {
                                                confirmingId = null
                                                confirm = Trigger.SAFE
                                            },
                                        )
                                    }
                                }
                                if (
                                    p.ready &&
                                    events.firstOrNull()?.phase == EmergencyPhase.MANUAL_ONLY &&
                                    events.firstOrNull()?.canPrepare() == true &&
                                    events.firstOrNull()?.revision == p.revision
                                ) {
                                    TonalPillButton(
                                        stringResource(R.string.emergency_action_prepare_messages),
                                        onClick = { manual = events.first() },
                                    )
                                }
                            }
                            screen == EmergencyPage.CONTACTS -> {
                                Panel {
                                    Text(stringResource(R.string.emergency_contacts_intro))
                                    p.contacts.forEach { a ->
                                        CardRow(
                                            title = a.name,
                                            subtitle = if (a.relation.isNotBlank()) {
                                                stringResource(R.string.emergency_contact_masked, a.relation, a.number.takeLast(4))
                                            } else {
                                                "••• ${a.number.takeLast(4)}"
                                            },
                                            trailing = {
                                                Text(
                                                    stringResource(
                                                        if (a.active) R.string.emergency_contact_active_chevron else R.string.emergency_contact_off_chevron,
                                                    ),
                                                )
                                            },
                                            onClick = {
                                                editor = a
                                                editSession++
                                                dirty = false
                                                page = EmergencyPage.CONTACT
                                            },
                                        )
                                    }
                                    if (p.contacts.size < 3) {
                                        TonalPillButton(
                                            stringResource(R.string.emergency_add_contact),
                                            onClick = {
                                                editor = Contact()
                                                editSession++
                                                dirty = false
                                                page = EmergencyPage.CONTACT
                                            },
                                        )
                                    }
                                }
                            }
                            screen == EmergencyPage.CONTACT -> EditContact(
                                person = editor,
                                p = p,
                                onDirty = { if (page == EmergencyPage.CONTACT) dirty = it },
                                done = ::save,
                            )
                            screen == EmergencyPage.CONTENTS -> {
                                FieldsEditor(defaults, SMS_LANG_AUTO) { defaults = it }
                                PillButton(
                                    stringResource(R.string.emergency_save_shared),
                                    onClick = { save(p.copy(defaults = defaults)) },
                                )
                            }
                            screen == EmergencyPage.LOCATION -> {
                                if (pending == null && simulation == 0L && page == screen) {
                                    LocationCheck(track = vm::trackLocation) {
                                        preciseRequest.launch(
                                            arrayOf(
                                                Manifest.permission.ACCESS_COARSE_LOCATION,
                                                Manifest.permission.ACCESS_FINE_LOCATION,
                                            ),
                                        )
                                    }
                                }
                            }
                            screen == EmergencyPage.AUTOMATIC -> {
                                Panel {
                                    Heading(stringResource(if (auto) R.string.emergency_auto_title else R.string.emergency_auto_reminders_title))
                                    Text(stringResource(if (auto) R.string.emergency_auto_body else R.string.emergency_manual_body))
                                    Trigger.entries.take(4).forEach { t ->
                                        Option(stringResource(t.labelRes()), t in p.triggers) { checked ->
                                            save(p.copy(triggers = if (checked) p.triggers + t else p.triggers - t))
                                        }
                                    }
                                }
                            }
                            screen == EmergencyPage.DELIVERY -> {
                                fun openSettings(action: String) {
                                    runCatching {
                                        ctx.startActivity(Intent(action, Uri.parse("package:${ctx.packageName}")))
                                    }.onFailure { status = openSettingsHint }
                                }
                                Panel {
                                    Heading(stringResource(R.string.emergency_delivery_title))
                                    Text(
                                        stringResource(readiness?.labelRes() ?: R.string.emergency_status_checking),
                                        color = if (readiness?.isActionRequired == true) c.statusWarn else c.onSurfaceVariant,
                                    )
                                    if (BuildConfig.DIRECT_SMS) {
                                        OverlayOption()
                                        Text(
                                            stringResource(R.string.emergency_direct_lockscreen_note),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = c.onSurfaceVariant,
                                        )
                                    }
                                    Text(
                                        stringResource(
                                            R.string.emergency_delivery_notifications,
                                            stringResource(if (ctx.alertable()) R.string.emergency_state_allowed else R.string.emergency_status_action_required),
                                        ),
                                    )
                                    if (BuildConfig.DIRECT_SMS) {
                                        Text(
                                            stringResource(
                                                R.string.emergency_delivery_countdown,
                                                stringResource(if (ctx.exact() && ctx.boot() >= 0) R.string.emergency_state_available else R.string.emergency_status_action_required),
                                            ),
                                        )
                                    }
                                    Text(
                                        stringResource(
                                            R.string.emergency_delivery_sms,
                                            stringResource(if (direct) R.string.emergency_state_direct else R.string.emergency_state_confirm_each),
                                        ),
                                    )
                                    if (BuildConfig.DIRECT_SMS) {
                                        Text(
                                            stringResource(
                                                R.string.emergency_delivery_sms_permission,
                                                stringResource(
                                                    if (ctx.allowed(Manifest.permission.SEND_SMS)) {
                                                        R.string.emergency_state_allowed
                                                    } else {
                                                        R.string.emergency_state_not_granted
                                                    },
                                                ),
                                            ),
                                        )
                                        val simValue = when {
                                            defaultSim() < 0 -> R.string.emergency_state_select_sim
                                            p.direct && p.sim != defaultSim() -> R.string.emergency_state_sim_changed
                                            p.direct -> R.string.emergency_state_confirmed
                                            else -> R.string.emergency_state_sim_not_confirmed
                                        }
                                        Text(stringResource(R.string.emergency_delivery_sim, stringResource(simValue)))
                                    }
                                    val locValue = when {
                                        !needsLocation -> R.string.emergency_state_not_requested
                                        ctx.allowed(Manifest.permission.ACCESS_FINE_LOCATION) -> R.string.emergency_state_precise
                                        ctx.allowed(Manifest.permission.ACCESS_COARSE_LOCATION) -> R.string.emergency_state_approximate
                                        else -> R.string.emergency_state_unavailable
                                    }
                                    Text(stringResource(R.string.emergency_delivery_location, stringResource(locValue)))
                                    if (needsLocation && !ctx.allowed(Manifest.permission.ACCESS_FINE_LOCATION)) {
                                        TonalPillButton(
                                            stringResource(R.string.emergency_allow_precise_location),
                                            onClick = {
                                                preciseRequest.launch(
                                                    arrayOf(
                                                        Manifest.permission.ACCESS_COARSE_LOCATION,
                                                        Manifest.permission.ACCESS_FINE_LOCATION,
                                                    ),
                                                )
                                            },
                                        )
                                    }
                                    if (!ctx.alertable()) {
                                        TonalPillButton(
                                            stringResource(R.string.emergency_allow_notifications),
                                            onClick = {
                                                if (Build.VERSION.SDK_INT >= 33 && !ctx.allowed(Manifest.permission.POST_NOTIFICATIONS)) {
                                                    permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                                                } else {
                                                    openSettings(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                                                }
                                            },
                                        )
                                    }
                                    if (BuildConfig.DIRECT_SMS) {
                                        Text(stringResource(R.string.emergency_direct_sim_hint))
                                        if (!ctx.allowed(Manifest.permission.SEND_SMS)) {
                                            TonalPillButton(
                                                stringResource(R.string.emergency_allow_sms),
                                                onClick = {
                                                    val host = ctx as? android.app.Activity
                                                    if (smsRequested && host != null && !host.shouldShowRequestPermissionRationale(Manifest.permission.SEND_SMS)) {
                                                        openSettings(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                                                    } else {
                                                        smsRequested = true
                                                        permission.launch(Manifest.permission.SEND_SMS)
                                                    }
                                                },
                                            )
                                        } else if (defaultSim() < 0) {
                                            Text(stringResource(R.string.emergency_choose_default_sim))
                                        } else {
                                            Option(stringResource(R.string.emergency_send_direct_sim, defaultSim()), direct) {
                                                save(p.copy(direct = it, sim = defaultSim()))
                                            }
                                        }
                                        if (p.direct && !direct) {
                                            TonalPillButton(
                                                stringResource(R.string.emergency_disable_direct_sms),
                                                onClick = { save(p.copy(direct = false, sim = -1)) },
                                            )
                                        }
                                        if (!ctx.exact() && Build.VERSION.SDK_INT >= 31) {
                                            Text(stringResource(R.string.emergency_exact_alarm_hint))
                                            TonalPillButton(
                                                stringResource(R.string.emergency_allow_alarms),
                                                onClick = { openSettings(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM) },
                                            )
                                        }
                                        if (needsLocation && ctx.allowed(Manifest.permission.ACCESS_COARSE_LOCATION)) {
                                            Text(stringResource(R.string.emergency_bg_location_hint))
                                            if (Build.VERSION.SDK_INT >= 29 && !ctx.allowed(Manifest.permission.ACCESS_BACKGROUND_LOCATION)) {
                                                TonalPillButton(
                                                    stringResource(R.string.emergency_review_bg_location),
                                                    onClick = { openSettings(Settings.ACTION_APPLICATION_DETAILS_SETTINGS) },
                                                )
                                            } else {
                                                Option(stringResource(R.string.emergency_bg_location_toggle), p.backgroundLocation) {
                                                    save(p.copy(backgroundLocation = it))
                                                }
                                            }
                                        }
                                    } else {
                                        Text(stringResource(R.string.emergency_play_edition_hint))
                                    }
                                    if (needsLocation && !ctx.allowed(Manifest.permission.ACCESS_COARSE_LOCATION)) {
                                        Text(stringResource(R.string.emergency_location_unavailable))
                                    }
                                    TonalPillButton(
                                        stringResource(R.string.emergency_review_permissions),
                                        onClick = { openSettings(Settings.ACTION_APPLICATION_DETAILS_SETTINGS) },
                                    )
                                }
                            }
                            screen == EmergencyPage.PRACTICE -> {
                                if (BuildConfig.DIRECT_SMS) {
                                    Panel { OverlayOption() }
                                }
                                Panel {
                                    Text(stringResource(R.string.emergency_practice_intro))
                                    Text(
                                        stringResource(readiness?.labelRes() ?: R.string.emergency_status_checking),
                                        color = if (readiness?.isActionRequired == true) c.statusWarn else c.onSurfaceVariant,
                                    )
                                    TonalPillButton(
                                        stringResource(R.string.emergency_try_simulation),
                                        onClick = { vm.rehearse() },
                                    )
                                    if (p.ready) {
                                        TonalPillButton(
                                            stringResource(R.string.emergency_send_test),
                                            onClick = {
                                                confirmingId = null
                                                confirm = Trigger.TEST
                                            },
                                        )
                                    }
                                    TonalPillButton(
                                        stringResource(R.string.emergency_explore_heartline),
                                        onClick = { page = EmergencyPage.EXPLORE },
                                    )
                                }
                            }
                            screen == EmergencyPage.ACTIVITY -> {
                                ActivityLog(
                                    if (focused == null) events else events.filter { it.id == focused },
                                    receipts,
                                    p,
                                ) { manual = it }
                            }
                            screen == EmergencyPage.EXPLORE -> Unit
                        }
                        Spacer(Modifier.height(20.dp))
                    }
                }
            }
        }
    }
    LaunchedEffect(pending?.id) {
        confirm = null
        confirmingId = null
    }
    confirm?.let { t ->
        val requestId = confirmingId
        var preview by remember(t) { mutableStateOf<Point?>(null) }
        val p = config ?: return@let
        val preparing = t == Trigger.SOS && requestId == null && ctx.direct(p) && p.locationSelected()
        LaunchedEffect(preparing, p.revision) {
            if (preparing) vm.trackLocation(30_000L) { preview = it }
        }
        val ids = if (t == Trigger.SAFE) {
            val lastEmergency = events.firstOrNull {
                it.phase in deliveryPhases && !it.isTest() &&
                    it.canPrepare()
            }
            receipts
                .filter { it.event == lastEmergency?.id }
                .groupBy { it.person }
                .filterValues { combinedStatus(it) in listOf(DeliveryState.SENT, DeliveryState.DELIVERED) }
                .keys
        } else {
            p.active.map { it.id }.toSet()
        }
        val names = p.active.filter { it.id in ids }.joinToString { it.name }
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(stringResource(t.labelRes())) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.emergency_confirm_real_sms, names))
                    if (preparing) {
                        val fix = preview
                        Text(
                            if (fix != null) {
                                stringResource(R.string.emergency_confirm_phone_loc, fix.accuracy)
                            } else {
                                stringResource(R.string.emergency_confirm_no_fix)
                            },
                        )
                    }
                }
            },
            dismissButton = {
                TextButton({ confirm = null }) { Text(stringResource(R.string.emergency_action_cancel)) }
            },
            confirmButton = {
                Button(
                    onClick = {
                        confirm = null
                        busy = true
                        scope.launch {
                            try {
                                if (requestId != null) {
                                    vm.expire(requestId, early = true)
                                } else {
                                    val newId = java.util.UUID.randomUUID().toString()
                                    val resultCode = vm.manual(p, t, ids, preview, id = newId, immediate = true)
                                    status = ctx.getString(emergencyPhaseRes(resultCode))
                                    if (resultCode == EmergencyPhase.CONFIRM_ON_PHONE) {
                                        vm.event(newId)?.let { manual = it }
                                    }
                                }
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                status = submitError
                            } finally {
                                busy = false
                            }
                        }
                    },
                    enabled = !busy,
                ) {
                    Text(stringResource(if (ctx.direct(p)) R.string.emergency_action_send_direct else R.string.emergency_action_send_draft))
                }
            },
        )
    }
}

@Composable
internal fun ContactReminder() {
    val context = LocalContext.current
    val vm: EmergencyViewModel = koinViewModel()
    val prefs = remember { context.getSharedPreferences("introduction", 0) }
    var seen by remember { mutableStateOf(prefs.getBoolean("seen", false)) }
    val readiness by vm.readiness.collectAsStateWithLifecycle()
    val issue = readiness.isActionRequired
    LifecycleResumeEffect(Unit) {
        vm.refresh()
        onPauseOrDispose {}
    }
    fun dismiss() {
        prefs.edit().putBoolean("seen", true).apply()
        seen = true
    }
    if (issue || !seen) {
        Box(Modifier.padding(horizontal = 20.dp)) {
            Panel {
                Heading(stringResource(if (issue) R.string.emergency_reminder_issue_title else R.string.emergency_reminder_setup_title))
                Text(stringResource(if (issue) R.string.emergency_reminder_issue_body else R.string.emergency_reminder_setup_body))
                TonalPillButton(
                    stringResource(if (issue) R.string.emergency_reminder_issue_action else R.string.emergency_reminder_setup_action),
                    onClick = {
                        dismiss()
                        context.startActivity(EmergencyIntents.openHelp(context))
                    },
                )
                if (!issue) {
                    TextButton(::dismiss) { Text(stringResource(R.string.action_maybe_later)) }
                }
            }
        }
    }
}

@Composable
private fun RequestButton(confirm: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val held by source.collectIsPressedAsState()
    val progress = remember { Animatable(0f) }
    var completed by remember { mutableStateOf(false) }
    var showHoldHint by remember { mutableStateOf(false) }
    LaunchedEffect(held) {
        if (held) {
            completed = false
            showHoldHint = false
            progress.animateTo(1f, tween(3_000, easing = LinearEasing))
            completed = true
            showHoldHint = false
            confirm()
        } else {
            progress.snapTo(0f)
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Button(
            onClick = {
                if (completed) {
                    completed = false
                } else {
                    showHoldHint = true
                }
            },
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            interactionSource = source,
            colors = ButtonDefaults.buttonColors(containerColor = HeartlineTheme.colors.statusAlert),
        ) {
            if (held) {
                CircularProgressIndicator(
                    progress = { progress.value },
                    modifier = Modifier.size(22.dp),
                    color = LocalContentColor.current,
                )
            }
            Text(stringResource(R.string.emergency_action_request_help))
        }
        if (showHoldHint) {
            Text(
                text = stringResource(R.string.emergency_hold_request_hint),
                style = MaterialTheme.typography.bodySmall,
                color = HeartlineTheme.colors.onSurfaceVariant,
            )
        }
    }
}
