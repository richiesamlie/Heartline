// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.nav

import com.heartline.shared.measure.RemoteMeasureLink
import com.heartline.shared.model.Metric

/** Centralized Wear app route constants shared across navigation, tiles, complications, and deep links. */
object WatchRoutes {
    const val LAUNCHER = "launcher"
    const val ECG = "ecg"
    const val HISTORY = "history"
    const val RECORD = "record/{id}"
    const val METRIC_HISTORY = "history/{metric}"
    const val ALERT = "alerts/{id}"
    const val HEART_RATE = "heart_rate"
    const val BLOOD_PRESSURE = "blood_pressure"
    const val BP_CALIBRATION = "bp_calibration"
    const val SETUP = "setup"
    const val BREATHE = "breathe"
    const val UPDATES = "updates"
    const val DEV_MODE = "dev_mode"
    const val DIAGNOSTICS = "diagnostics"
    const val SETTINGS = "settings"
    const val SLEEP = "sleep"
    const val QUICK = "quick/{metric}"
    const val OPTIONS = "options/{metric}"

    /** A measurement the phone started: `remote/<METRIC>?session=<id>[&round=<n>&capture=<id>]`. */
    const val REMOTE = "remote/{metric}?session={session}&round={round}&capture={capture}"
    const val EXTRA_ROUTE = "route"
    const val EXTRA_INTERNAL_NONCE = "internal_nonce"

    fun options(metric: Metric) = "options/${metric.name}"

    fun quick(metric: Metric) = "quick/${metric.name}"

    fun metricHistory(metric: Metric) = "history/${metric.name}"

    fun alert(id: String) = "alerts/$id"

    fun measure(metric: Metric) = when (metric) {
        Metric.ECG -> ECG
        Metric.HEART_RATE -> HEART_RATE
        Metric.BLOOD_PRESSURE -> BLOOD_PRESSURE
        else -> quick(metric)
    }

    val QUICK_METRICS: Set<Metric> = setOf(
        Metric.SPO2,
        Metric.SKIN_TEMPERATURE,
        Metric.BODY_COMPOSITION,
        Metric.STRESS,
    )

    private val ALERT_ROUTE = Regex("alerts/[a-zA-Z0-9._:-]{1,128}")

    /** Non-sensor screens that any external deep link may safely open. */
    fun isPassiveExternal(route: String) = route in setOf(HISTORY, UPDATES, BREATHE, SLEEP, SETUP) ||
        ALERT_ROUTE.matches(route)

    /** Screens the phone, notifications, tiles and complications may open. */
    fun isExternal(route: String) = route in setOf(ECG, HEART_RATE, BLOOD_PRESSURE, BP_CALIBRATION, HISTORY, UPDATES, BREATHE, SLEEP) ||
        ALERT_ROUTE.matches(route) ||
        (route.startsWith("quick/") && QUICK_METRICS.any { route == quick(it) }) ||
        RemoteMeasureLink.parse(route) != null
}
