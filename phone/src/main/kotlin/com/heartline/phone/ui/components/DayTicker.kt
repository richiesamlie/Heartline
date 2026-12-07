// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.ui.components

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf

/**
 * Emits the current local calendar date and rolls over automatically at each midnight, or
 * emits [pinned] immediately when supplied by unit tests.
 */
internal fun dayFlow(
    pinned: LocalDate?,
    now: () -> Long = System::currentTimeMillis,
    zone: () -> ZoneId = ZoneId::systemDefault,
): Flow<LocalDate> {
    if (pinned != null) return flowOf(pinned)
    return flow {
        while (true) {
            val z = zone()
            val nowMs = now()
            val day = Instant.ofEpochMilli(nowMs).atZone(z).toLocalDate()
            emit(day)
            val nextMidnightMs = day.plusDays(1).atStartOfDay(z).toInstant().toEpochMilli()
            delay((nextMidnightMs - nowMs).coerceAtLeast(1_000L))
        }
    }.distinctUntilChanged()
}
