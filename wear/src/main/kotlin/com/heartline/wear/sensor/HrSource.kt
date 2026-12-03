// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.wear.sensor

import com.heartline.shared.hr.HrSample
import kotlinx.coroutines.flow.Flow

/** HEART_RATE_CONTINUOUS: ~1 Hz heart rate with inter-beat intervals. */
interface HrSource {
    fun stream(): Flow<HrSample>

    /**
     * Asks the tracker for the readings it is still holding (it sends them in batches, minutes
     * late while the screen is off). True once they were delivered; false when it can't.
     */
    suspend fun flush(): Boolean = false

    /** True while someone is listening to the tracker (a screen, stress or a background window). */
    val isActive: Boolean get() = false
}
