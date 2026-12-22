// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.ui.onboarding

import android.app.TimePickerDialog
import android.text.format.DateFormat
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.heartline.phone.R
import com.heartline.phone.ui.components.CardRow
import com.heartline.phone.ui.components.PillButton
import com.heartline.phone.ui.onboarding.MonitoringSetup.Hours

@Composable
internal fun scheduleLabel(hours: Hours): String =
    MonitoringSetup.hoursLabel(hours, DateFormat.is24HourFormat(LocalContext.current))
        ?: stringResource(R.string.setup_quiet_none)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SchedulePicker(
    title: String,
    choices: List<Hours>,
    current: Hours,
    dismiss: () -> Unit,
    apply: (Hours) -> Unit,
) {
    val context = LocalContext.current
    var start by rememberSaveable { mutableIntStateOf(current.start) }
    var end by rememberSaveable { mutableIntStateOf(current.end) }
    val selected = Hours(start, end)
    val minutes = (end - start + 1440) % 1440
    fun pick(first: Boolean) {
        val time = if (first) start else end
        TimePickerDialog(
            context,
            { _, h, m -> if (first) start = h * 60 + m else end = h * 60 + m },
            time / 60,
            time % 60,
            DateFormat.is24HourFormat(context),
        ).show()
    }
    ModalBottomSheet(onDismissRequest = dismiss) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 12.dp)) {
            Text(title, style = MaterialTheme.typography.titleLarge)
            choices.forEach { option ->
                CardRow(
                    scheduleLabel(option),
                    leading = { RadioButton(selected == option, onClick = null) },
                    onClick = {
                        start = option.start
                        end = option.end
                    },
                )
            }
            Text(stringResource(R.string.schedule_custom_title), style = MaterialTheme.typography.titleMedium)
            val label = MonitoringSetup.hoursLabel(selected, DateFormat.is24HourFormat(context))
            val selectTime = stringResource(R.string.schedule_select_time)
            CardRow(
                stringResource(R.string.schedule_from),
                subtitle = label?.substringBefore("–") ?: selectTime,
                onClick = { pick(true) },
            )
            CardRow(
                stringResource(R.string.schedule_until),
                subtitle = label?.substringAfter("–") ?: selectTime,
                onClick = { pick(false) },
            )
            val valid = minutes > 0 || selected in choices
            if (minutes > 0) {
                Text(stringResource(R.string.schedule_duration, minutes / 60, minutes % 60))
            }
            if (!valid) {
                Text(stringResource(R.string.schedule_invalid))
            }
            PillButton(
                stringResource(R.string.action_apply),
                {
                    apply(selected)
                    dismiss()
                },
                Modifier.padding(top = 12.dp),
                enabled = valid,
            )
        }
    }
}
