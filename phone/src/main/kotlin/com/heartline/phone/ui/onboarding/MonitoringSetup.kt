// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.ui.onboarding

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.heartline.bubbles.icons.MonitorHeart
import com.heartline.bubbles.icons.NotificationsActive
import com.heartline.bubbles.icons.SelfImprovement
import com.heartline.bubbles.icons.Thermostat
import com.heartline.bubbles.icons.WaterDrop
import com.heartline.phone.R
import com.heartline.phone.ui.components.CardRow
import com.heartline.phone.ui.components.Chip
import com.heartline.phone.ui.components.IconBadge
import com.heartline.phone.ui.components.OneUiSwitch
import com.heartline.phone.ui.components.PillButton
import com.heartline.phone.ui.components.ReachabilityScaffold
import com.heartline.phone.ui.components.RoundedCard
import com.heartline.phone.ui.components.gutter
import com.heartline.phone.ui.settings.ChoiceDialog
import com.heartline.phone.ui.settings.label
import com.heartline.phone.ui.theme.HeartlineTheme
import com.heartline.shared.hr.AlertSensitivity
import com.heartline.shared.hr.Answer
import com.heartline.shared.hr.HealthContext
import com.heartline.shared.hr.MonitorSettings
import com.heartline.shared.model.Metric
import com.heartline.shared.sync.Protocol
import org.koin.androidx.compose.koinViewModel
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * The monitoring setup (first run and once after an update): the wearer chooses health monitoring
 * and its parts, answers the required health questions, and may fine-tune the rest; our defaults
 * stand for anything skipped. Pure, so the effect of each answer is unit tested.
 */
object MonitoringSetup {
    /** A usual-hours choice: start and end minute of the day. */
    data class Hours(val start: Int, val end: Int)

    val QUIET_CHOICES = listOf(Hours(22 * 60, 7 * 60), Hours(23 * 60, 8 * 60), Hours(0, 0))
    val SLEEP_CHOICES = listOf(Hours(22 * 60, 6 * 60), Hours(23 * 60, 7 * 60), Hours(0, 8 * 60))

    /** The setup's answers on top of [base] (the switches follow the answers: [MonitorSettings.normalized]). */
    fun apply(base: MonitorSettings, monitoring: Boolean, draft: MonitorSettings): MonitorSettings = base.copy(
        heartAlerts = draft.heartAlerts,
        spo2Monitoring = draft.spo2Monitoring,
        skinTempMonitoring = draft.skinTempMonitoring,
        stressMonitoring = draft.stressMonitoring,
        stressNotifications = draft.stressNotifications,
        spo2InSleep = draft.spo2InSleep,
        spo2EveryMinutes = draft.spo2EveryMinutes,
        alertSensitivity = draft.alertSensitivity,
        health = draft.health,
        quietStartMinute = draft.quietStartMinute,
        quietEndMinute = draft.quietEndMinute,
        sleepStartMinute = draft.sleepStartMinute,
        sleepEndMinute = draft.sleepEndMinute,
    ).withMonitoring(monitoring)

    /**
     * New health answers on the draft. Saying yes to a lung condition proposes blood oxygen every 30
     * minutes (the optional page can turn it back); other answers leave the interval alone.
     */
    fun withHealth(draft: MonitorSettings, health: HealthContext): MonitorSettings =
        draft.copy(health = health, spo2EveryMinutes = if (health.lung && !draft.health.lung) 30 else draft.spo2EveryMinutes)

    /** Preserve existing preferences and the recommendation from the required health answers. */
    fun skipOptional(initial: MonitorSettings, draft: MonitorSettings): MonitorSettings = draft.copy(
        alertSensitivity = initial.alertSensitivity,
        health = draft.health.copy(enduranceTraining = initial.health.enduranceTraining, pregnant = initial.health.pregnant),
        stressNotifications = initial.stressNotifications,
        spo2InSleep = initial.spo2InSleep,
        spo2EveryMinutes = if (draft.health.lung && !initial.health.lung) 30 else initial.spo2EveryMinutes,
        sleepStartMinute = initial.sleepStartMinute,
        sleepEndMinute = initial.sleepEndMinute,
        quietStartMinute = initial.quietStartMinute,
        quietEndMinute = initial.quietEndMinute,
    )

    /** What the answers changed, as string resources for the summary. */
    fun adjustments(s: MonitorSettings): List<Int> = buildList {
        val h = s.health
        if (h.rateLowering) add(R.string.setup_adjust_medicine)
        if (h.af) add(R.string.setup_adjust_af)
        if (h.device) add(R.string.setup_adjust_device)
        if (h.lung) add(R.string.setup_adjust_lung)
        if (h.enduranceTraining) add(R.string.setup_adjust_endurance)
        if (h.pregnant) add(R.string.setup_adjust_pregnant)
    }

    fun hoursLabel(h: Hours, use24: Boolean = true): String? {
        if (h.start == h.end) return null
        val format = DateTimeFormatter.ofPattern(if (use24) "HH:mm" else "h:mm a")
        fun time(m: Int) = LocalTime.ofSecondOfDay(m.coerceIn(0, 1439) * 60L).format(format)
        return "${time(h.start)}–${time(h.end)}"
    }

    /** Merge only fields edited on this screen into the latest phone/watch snapshot. */
    fun merge(base: MonitorSettings, result: MonitorSettings, latest: MonitorSettings, answersOnly: Boolean): MonitorSettings {
        val a = base.health
        val b = result.health
        val health = latest.health.copy(
            rateLoweringMedicine = if (a.rateLoweringMedicine != b.rateLoweringMedicine) b.rateLoweringMedicine else latest.health.rateLoweringMedicine,
            atrialFibrillation = if (a.atrialFibrillation != b.atrialFibrillation) b.atrialFibrillation else latest.health.atrialFibrillation,
            heartDevice = if (a.heartDevice != b.heartDevice) b.heartDevice else latest.health.heartDevice,
            lungCondition = if (a.lungCondition != b.lungCondition) b.lungCondition else latest.health.lungCondition,
            pregnant = if (a.pregnant != b.pregnant) b.pregnant else latest.health.pregnant,
            enduranceTraining = if (a.enduranceTraining != b.enduranceTraining) b.enduranceTraining else latest.health.enduranceTraining,
        )
        val merged = latest.copy(health = health)
        if (answersOnly) return merged.withMonitoring(latest.heartMonitoring)
        return merged.copy(
            heartAlerts = if (base.heartAlerts != result.heartAlerts) result.heartAlerts else latest.heartAlerts,
            spo2Monitoring = if (base.spo2Monitoring != result.spo2Monitoring) result.spo2Monitoring else latest.spo2Monitoring,
            skinTempMonitoring = if (base.skinTempMonitoring != result.skinTempMonitoring) result.skinTempMonitoring else latest.skinTempMonitoring,
            stressMonitoring = if (base.stressMonitoring != result.stressMonitoring) result.stressMonitoring else latest.stressMonitoring,
            stressNotifications = if (base.stressNotifications != result.stressNotifications) result.stressNotifications else latest.stressNotifications,
            spo2InSleep = if (base.spo2InSleep != result.spo2InSleep) result.spo2InSleep else latest.spo2InSleep,
            spo2EveryMinutes = if (base.spo2EveryMinutes != result.spo2EveryMinutes) result.spo2EveryMinutes else latest.spo2EveryMinutes,
            alertSensitivity = if (base.alertSensitivity != result.alertSensitivity) result.alertSensitivity else latest.alertSensitivity,
            quietStartMinute = if (base.quietStartMinute != result.quietStartMinute) result.quietStartMinute else latest.quietStartMinute,
            quietEndMinute = if (base.quietEndMinute != result.quietEndMinute) result.quietEndMinute else latest.quietEndMinute,
            sleepStartMinute = if (base.sleepStartMinute != result.sleepStartMinute) result.sleepStartMinute else latest.sleepStartMinute,
            sleepEndMinute = if (base.sleepEndMinute != result.sleepEndMinute) result.sleepEndMinute else latest.sleepEndMinute,
        ).withMonitoring(result.heartMonitoring)
    }
}

@Composable
private fun SetupPage(
    title: String,
    back: (() -> Unit)?,
    primary: String,
    proceed: () -> Unit,
    secondary: String? = null,
    skip: (() -> Unit)? = null,
    enabled: Boolean = true,
    subtitle: String? = null,
    content: LazyListScope.() -> Unit,
) {
    Column(Modifier.background(HeartlineTheme.colors.background).navigationBarsPadding()) {
        ReachabilityScaffold(title, Modifier.weight(1f), subtitle = subtitle, onBack = back, content = content)
        Column(Modifier.gutter().padding(vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            PillButton(primary, proceed, enabled = enabled)
            if (skip != null && secondary != null) {
                TextButton(skip, Modifier.fillMaxWidth()) {
                    Text(secondary, color = HeartlineTheme.colors.onBackground, textAlign = TextAlign.Center)
                }
            }
        }
    }
}

private enum class Step { MONITORING, PARTS, HEALTH, OPTIONAL, SUMMARY }

private val monitorSettingsSaver = Saver<MonitorSettings, String>(
    save = { Protocol.json.encodeToString(MonitorSettings.serializer(), it) },
    restore = { runCatching { Protocol.json.decodeFromString(MonitorSettings.serializer(), it) }.getOrNull() },
)

/**
 * The setup pages. [initial]: the current settings (an update or a later edit keeps them as the
 * starting point). [onFinish] gets the new settings. [startStep] is for screenshots.
 */
@Composable
fun MonitoringSetupFlow(
    initial: MonitorSettings,
    onFinish: (MonitorSettings) -> Unit,
    onBack: (() -> Unit)? = null,
    startStep: Int = 0,
) {
    var step by rememberSaveable { mutableIntStateOf(startStep) }
    var monitoring by rememberSaveable { mutableStateOf(if (startStep > 0 || initial.health.answered) initial.heartMonitoring else null) }
    var draft by rememberSaveable(stateSaver = monitorSettingsSaver) { mutableStateOf(initial) }
    val back: (() -> Unit)? = if (step > 0) {
        { step = if (Step.entries[step] == Step.SUMMARY && monitoring == false) Step.MONITORING.ordinal else step - 1 }
    } else {
        onBack
    }
    BackHandler(enabled = step > 0 && back != null) { back?.invoke() }
    when (Step.entries[step]) {
        Step.MONITORING -> MonitoringPage(monitoring, back) { on ->
            monitoring = on
            step = if (on) Step.PARTS.ordinal else Step.SUMMARY.ordinal
        }
        Step.PARTS -> PartsPage(draft, back, { draft = it }) { step = Step.HEALTH.ordinal }
        Step.HEALTH -> HealthPage(draft.health, back, { draft = MonitoringSetup.withHealth(draft, it) }) { step = Step.OPTIONAL.ordinal }
        Step.OPTIONAL -> OptionalPage(
            draft,
            back,
            { draft = it },
            onNext = { step = Step.SUMMARY.ordinal },
            onSkip = {
                draft = MonitoringSetup.skipOptional(initial, draft)
                step = Step.SUMMARY.ordinal
            },
        )
        Step.SUMMARY -> {
            val result = MonitoringSetup.apply(initial, monitoring == true, draft)
            SummaryPage(result, back) { onFinish(result) }
        }
    }
}

@Composable
private fun Body(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = HeartlineTheme.colors.onSurfaceVariant, modifier = Modifier.gutter())
}

@Composable
private fun MonitoringPage(choice: Boolean?, onBack: (() -> Unit)?, onChoose: (Boolean) -> Unit) {
    val c = HeartlineTheme.colors
    SetupPage(
        title = stringResource(R.string.setup_monitoring_title),
        back = onBack,
        primary = stringResource(R.string.setup_monitoring_on),
        proceed = { onChoose(true) },
        secondary = stringResource(R.string.setup_monitoring_later),
        skip = { onChoose(false) },
        subtitle = stringResource(R.string.setup_required),
    ) {
        item { Illustration(Scene.MONITOR, 132) }
        item { Body(stringResource(R.string.setup_monitoring_body)) }
        item {
            var expanded by rememberSaveable { mutableStateOf(false) }
            RoundedCard(Modifier.gutter().padding(top = 16.dp), contentPadding = 0.dp) {
                CardRow(stringResource(R.string.setup_heart_and_rhythm), leading = { IconBadge(Icons.Rounded.MonitorHeart, c.heartRate) })
                CardRow(stringResource(R.string.settings_part_spo2), leading = { IconBadge(Icons.Rounded.WaterDrop, c.spo2) })
                CardRow(stringResource(R.string.settings_part_temp), leading = { IconBadge(Icons.Rounded.Thermostat, c.temp) })
                CardRow(stringResource(R.string.settings_part_stress), leading = { IconBadge(Icons.Rounded.SelfImprovement, c.metric(Metric.STRESS)) })
                CardRow(
                    stringResource(R.string.setup_battery_info_title),
                    subtitle = if (expanded) stringResource(R.string.setup_battery_info_body) else null,
                    subtitleMaxLines = Int.MAX_VALUE,
                    onClick = { expanded = !expanded },
                )
            }
        }
        if (choice == false) item { Body(stringResource(R.string.setup_monitoring_later_note)) }
    }
}

@Composable
private fun PartsPage(draft: MonitorSettings, onBack: (() -> Unit)?, onDraft: (MonitorSettings) -> Unit, onNext: () -> Unit) {
    val colors = HeartlineTheme.colors
    SetupPage(
        stringResource(R.string.setup_parts_title),
        onBack,
        stringResource(R.string.action_continue),
        onNext,
        subtitle = stringResource(R.string.setup_parts_subtitle),
    ) {
        item {
            RoundedCard(Modifier.gutter(), contentPadding = 0.dp) {
                CardRow(
                    stringResource(R.string.settings_part_heart),
                    subtitle = stringResource(R.string.setup_part_heart),
                    leading = { IconBadge(Icons.Rounded.MonitorHeart, colors.heartRate) },
                    trailing = { OneUiSwitch(draft.heartAlerts) { onDraft(draft.copy(heartAlerts = it)) } },
                    showDivider = true,
                    subtitleMaxLines = Int.MAX_VALUE,
                )
                CardRow(
                    stringResource(R.string.settings_part_spo2),
                    subtitle = stringResource(R.string.setup_part_spo2),
                    leading = { IconBadge(Icons.Rounded.WaterDrop, colors.spo2) },
                    trailing = { OneUiSwitch(draft.spo2Monitoring) { onDraft(draft.copy(spo2Monitoring = it)) } },
                    showDivider = true,
                    subtitleMaxLines = Int.MAX_VALUE,
                )
                CardRow(
                    stringResource(R.string.settings_part_temp),
                    subtitle = stringResource(R.string.setup_part_temp),
                    leading = { IconBadge(Icons.Rounded.Thermostat, colors.temp) },
                    trailing = { OneUiSwitch(draft.skinTempMonitoring) { onDraft(draft.copy(skinTempMonitoring = it)) } },
                    showDivider = true,
                    subtitleMaxLines = Int.MAX_VALUE,
                )
                CardRow(
                    stringResource(R.string.settings_part_stress),
                    subtitle = stringResource(R.string.setup_part_stress),
                    leading = { IconBadge(Icons.Rounded.SelfImprovement, colors.metric(Metric.STRESS)) },
                    trailing = { OneUiSwitch(draft.stressMonitoring) { onDraft(draft.copy(stressMonitoring = it)) } },
                    subtitleMaxLines = Int.MAX_VALUE,
                )
            }
        }
        item { Spacer(Modifier.height(20.dp)) }
    }
}

@Composable
private fun AnswerRow(question: Int, answer: Answer?, onAnswer: (Answer) -> Unit) {
    val choices = listOf(
        stringResource(R.string.answer_yes) to Answer.YES,
        stringResource(R.string.answer_no) to Answer.NO,
        stringResource(R.string.answer_unsure) to Answer.UNSURE,
    )
    var open by rememberSaveable { mutableStateOf(false) }
    val title = stringResource(question)
    CardRow(
        title,
        subtitle = choices.find { it.second == answer }?.first ?: stringResource(R.string.setup_answer_choose),
        trailing = {
            Icon(
                androidx.compose.material.icons.Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = null,
                tint = HeartlineTheme.colors.onSurfaceVariant,
            )
        },
        showDivider = question != R.string.setup_q_lung,
        onClick = { open = true },
    )
    if (open) {
        ChoiceDialog<Answer?>(title, choices, answer, { open = false }) {
            if (it != null) onAnswer(it)
        }
    }
}

@Composable
internal fun HealthPage(
    health: HealthContext,
    onBack: (() -> Unit)?,
    onHealth: (HealthContext) -> Unit,
    editing: Boolean = false,
    onNext: () -> Unit,
) {
    SetupPage(
        stringResource(R.string.setup_health_title),
        onBack,
        stringResource(if (editing) R.string.action_save_changes else R.string.action_continue),
        onNext,
        enabled = health.answered,
    ) {
        item { Body(stringResource(R.string.setup_health_body)) }
        item { Spacer(Modifier.height(12.dp)) }
        item {
            RoundedCard(Modifier.gutter(), contentPadding = 0.dp) {
                AnswerRow(R.string.setup_q_medicine, health.rateLoweringMedicine) { onHealth(health.copy(rateLoweringMedicine = it)) }
                AnswerRow(R.string.setup_q_af, health.atrialFibrillation) { onHealth(health.copy(atrialFibrillation = it)) }
                AnswerRow(R.string.setup_q_device, health.heartDevice) { onHealth(health.copy(heartDevice = it)) }
                AnswerRow(R.string.setup_q_lung, health.lungCondition) { onHealth(health.copy(lungCondition = it)) }
            }
        }
        if (!health.answered) item { Body(stringResource(R.string.setup_health_needed)) }
        if (editing) {
            item {
                RoundedCard(Modifier.gutter().padding(top = 16.dp), contentPadding = 0.dp) {
                    CardRow(
                        stringResource(R.string.setup_endurance),
                        subtitle = stringResource(R.string.setup_endurance_text),
                        trailing = { OneUiSwitch(health.enduranceTraining) { onHealth(health.copy(enduranceTraining = it)) } },
                        showDivider = true,
                    )
                    CardRow(
                        stringResource(R.string.setup_pregnant),
                        subtitle = stringResource(R.string.setup_pregnant_text),
                        trailing = { OneUiSwitch(health.pregnant) { onHealth(health.copy(pregnant = it)) } },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OptionalPage(
    draft: MonitorSettings,
    onBack: (() -> Unit)?,
    onDraft: (MonitorSettings) -> Unit,
    onNext: () -> Unit,
    onSkip: () -> Unit,
) {
    val colors = HeartlineTheme.colors

    @Composable
    fun Switch(title: Int, subtitle: Int, checked: Boolean, divider: Boolean = true, onChange: (Boolean) -> Unit) = CardRow(
        stringResource(title),
        subtitle = stringResource(subtitle),
        trailing = { OneUiSwitch(checked, onChange) },
        showDivider = divider,
        subtitleMaxLines = Int.MAX_VALUE,
    )

    @Composable
    fun Hours(title: Int, choices: List<MonitoringSetup.Hours>, current: MonitoringSetup.Hours, onPick: (MonitoringSetup.Hours) -> Unit) {
        var open by rememberSaveable { mutableStateOf(false) }
        CardRow(
            stringResource(title),
            subtitle = scheduleLabel(current),
            trailing = {
                Icon(
                    androidx.compose.material.icons.Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                    contentDescription = null,
                    tint = colors.onSurfaceVariant,
                )
            },
            onClick = { open = true },
        )
        if (open) {
            SchedulePicker(stringResource(title), choices, current, { open = false }, onPick)
        }
    }

    SetupPage(
        stringResource(R.string.setup_optional_title),
        onBack,
        stringResource(R.string.action_continue),
        onNext,
        secondary = stringResource(R.string.setup_skip),
        skip = onSkip,
        subtitle = stringResource(R.string.setup_optional_subtitle),
    ) {
        item {
            RoundedCard(Modifier.gutter(), contentPadding = 0.dp) {
                Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
                    Text(stringResource(R.string.settings_sensitivity), style = MaterialTheme.typography.bodyLarge, color = colors.onBackground)
                    Spacer(Modifier.height(8.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        AlertSensitivity.entries.forEach { s ->
                            Chip(stringResource(s.label), selected = draft.alertSensitivity == s) {
                                onDraft(draft.copy(alertSensitivity = s))
                            }
                        }
                    }
                }
                Switch(R.string.setup_endurance, R.string.setup_endurance_text, draft.health.enduranceTraining) {
                    onDraft(draft.copy(health = draft.health.copy(enduranceTraining = it)))
                }
                Switch(R.string.setup_pregnant, R.string.setup_pregnant_text, draft.health.pregnant, divider = false) {
                    onDraft(draft.copy(health = draft.health.copy(pregnant = it)))
                }
            }
        }
        if (draft.spo2Monitoring || (draft.stressMonitoring && !draft.health.hrvUnreadable)) {
            item { Spacer(Modifier.height(16.dp)) }
            item {
                RoundedCard(Modifier.gutter(), contentPadding = 0.dp) {
                    if (draft.stressMonitoring && !draft.health.hrvUnreadable) {
                        Switch(R.string.setup_stress_notifications, R.string.setup_stress_notifications_text, draft.stressNotifications) {
                            onDraft(draft.copy(stressNotifications = it))
                        }
                    }
                    if (draft.spo2Monitoring) {
                        Switch(R.string.setup_spo2_sleep, R.string.setup_spo2_sleep_text, draft.spo2InSleep) {
                            onDraft(draft.copy(spo2InSleep = it))
                        }
                        Switch(R.string.setup_spo2_often, R.string.setup_spo2_often_text, draft.spo2Interval == 30, divider = false) {
                            onDraft(draft.copy(spo2EveryMinutes = if (it) 30 else 60))
                        }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
        item {
            RoundedCard(Modifier.gutter(), contentPadding = 0.dp) {
                Hours(R.string.setup_sleep_hours, MonitoringSetup.SLEEP_CHOICES, MonitoringSetup.Hours(draft.sleepStartMinute, draft.sleepEndMinute)) {
                    onDraft(draft.copy(sleepStartMinute = it.start, sleepEndMinute = it.end))
                }
                Hours(R.string.setup_quiet_hours, MonitoringSetup.QUIET_CHOICES, MonitoringSetup.Hours(draft.quietStartMinute, draft.quietEndMinute)) {
                    onDraft(draft.copy(quietStartMinute = it.start, quietEndMinute = it.end))
                }
            }
        }
    }
}

@Composable
private fun SummaryPage(result: MonitorSettings, onBack: (() -> Unit)?, onStart: () -> Unit) {
    val colors = HeartlineTheme.colors
    val on = stringResource(R.string.state_on)
    val off = stringResource(R.string.state_off)
    SetupPage(stringResource(R.string.setup_review_title), onBack, stringResource(R.string.action_continue), onStart) {
        item {
            RoundedCard(Modifier.gutter(), contentPadding = 0.dp) {
                CardRow(
                    stringResource(R.string.settings_heart_monitoring),
                    subtitle = if (result.heartMonitoring) on else stringResource(R.string.setup_summary_off),
                    leading = { IconBadge(Icons.Rounded.NotificationsActive, colors.heartRate) },
                    showDivider = result.heartMonitoring,
                    subtitleMaxLines = 3,
                )
                if (result.heartMonitoring) {
                    listOf(
                        R.string.settings_part_heart to result.heartActive,
                        R.string.settings_part_spo2 to result.spo2Active,
                        R.string.settings_part_temp to result.skinTempActive,
                        R.string.settings_part_stress to result.stressActive,
                    ).forEachIndexed { i, (name, active) ->
                        CardRow(
                            stringResource(name),
                            trailing = {
                                Text(if (active) on else off, color = if (active) colors.statusNormal else colors.onSurfaceVariant)
                            },
                            leading = {
                                IconBadge(
                                    listOf(
                                        Icons.Rounded.MonitorHeart,
                                        Icons.Rounded.WaterDrop,
                                        Icons.Rounded.Thermostat,
                                        Icons.Rounded.SelfImprovement,
                                    )[i],
                                    listOf(colors.heartRate, colors.spo2, colors.temp, colors.metric(Metric.STRESS))[i],
                                )
                            },
                            showDivider = i < 3,
                        )
                    }
                }
            }
        }
        val adjustments = MonitoringSetup.adjustments(result)
        if (adjustments.isNotEmpty()) {
            item { Spacer(Modifier.height(16.dp)) }
            item {
                var expanded by rememberSaveable { mutableStateOf(false) }
                RoundedCard(Modifier.gutter(), contentPadding = 0.dp) {
                    CardRow(
                        stringResource(R.string.setup_summary_adjusted),
                        trailing = { Text(if (expanded) "−" else "+", color = colors.onBackground) },
                        onClick = { expanded = !expanded },
                    )
                    if (expanded) {
                        adjustments.forEach { Body(stringResource(it)) }
                        Spacer(Modifier.height(16.dp))
                    }
                }
            }
        }
    }
}

@Composable
fun MonitoringSetupRoute(
    onDone: () -> Unit,
    onBack: (() -> Unit)? = null,
    editing: Boolean = false,
    upgrade: Boolean = false,
    revisit: Boolean = false,
) {
    val vm: MonitoringSetupViewModel = koinViewModel()
    val current by vm.current.collectAsStateWithLifecycle()
    val loaded = current ?: return
    val base by rememberSaveable(stateSaver = monitorSettingsSaver) { mutableStateOf(loaded) }
    var draft by rememberSaveable(stateSaver = monitorSettingsSaver) { mutableStateOf(base) }
    var discard by rememberSaveable { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val ctx = LocalContext.current
    val saveError = stringResource(R.string.setup_save_error)
    fun finish(result: MonitorSettings) {
        if (saving) return
        if (editing && result.health == base.health) return onDone()
        saving = true
        vm.finish(
            base = base,
            result = result,
            editing = editing,
            upgrade = upgrade,
            failed = {
                saving = false
                Toast.makeText(ctx, saveError, Toast.LENGTH_LONG).show()
            },
            onDone = {
                saving = false
                onDone()
            },
        )
    }
    if (saving) {
        Dialog(onDismissRequest = {}) {
            CircularProgressIndicator()
        }
    }
    if (editing || upgrade) {
        if (upgrade && (base.health.answered || !base.heartMonitoring)) {
            LaunchedEffect(Unit) { vm.completeUpgrade() }
            return
        }
        val back: () -> Unit = { if (draft.health != base.health) discard = true else onBack?.invoke() }
        BackHandler(editing) { back() }
        HealthPage(draft.health, if (editing) back else null, { draft = draft.copy(health = it) }, editing) { finish(draft) }
        if (discard) {
            AlertDialog(
                onDismissRequest = { discard = false },
                title = { Text(stringResource(R.string.setup_discard_title)) },
                confirmButton = {
                    TextButton({ onBack?.invoke() }) { Text(stringResource(R.string.action_discard)) }
                },
                dismissButton = {
                    TextButton({ discard = false }) { Text(stringResource(R.string.action_keep_editing)) }
                },
            )
        }
    } else {
        MonitoringSetupFlow(base, onFinish = ::finish, onBack = onBack, startStep = if (revisit && base.heartMonitoring) 1 else 0)
    }
}
