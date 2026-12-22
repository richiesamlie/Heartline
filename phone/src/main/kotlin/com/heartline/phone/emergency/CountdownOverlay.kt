// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.emergency

internal const val OVERLAY_PREFS = "emergency_panel"
internal const val OVERLAY_KEY_ENABLED = "enabled"

/** Decouples [EmergencyCenter] from the Compose floating countdown overlay in `ui/emergency/`. */
interface CountdownOverlay {
    var reviewing: Boolean

    fun show(id: String, due: Long, practice: Boolean, cancel: () -> Unit)

    fun hide(id: String)

    companion object {
        val NOOP: CountdownOverlay = object : CountdownOverlay {
            override var reviewing: Boolean = false

            override fun show(id: String, due: Long, practice: Boolean, cancel: () -> Unit) = Unit

            override fun hide(id: String) = Unit
        }
    }
}
