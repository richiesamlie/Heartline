// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.shared.nav

/** Where a screen was opened from outside the app (a widget, a tile, a notification…). */
enum class EntrySource(val tag: String) {
    WIDGET("widget"),
    QUICK_SETTINGS("qs"),
    NOTIFICATION("notif"),
    TILE("tile"),
    COMPLICATION("complication");

    companion object {
        fun of(tag: String?): EntrySource? = entries.firstOrNull { it.tag == tag }
    }
}

/** A route to open, where the request came from (null = from inside Heartline), and optional send time. */
data class EntryLink(val route: String, val source: EntrySource?, val sentAtMs: Long? = null) {
    /**
     * Opened from a home-screen or watch-face surface: the screen is the only one on the back
     * stack, so Back returns to where the user came from instead of the app's home.
     */
    val external: Boolean get() = source != null
}

object EntryLinks {
    const val PARAM = "src"
    const val SENT_AT_PARAM = "ts"
    const val MAX_LINK_AGE_MS = 60_000L

    /** [route] marked as opened from [source] (added as a `src` query parameter). */
    fun tag(route: String, source: EntrySource): String = route + (if ('?' in route) "&" else "?") + "$PARAM=${source.tag}"

    /** [route] stamped with when it was sent ([sentAtMs]), so stale delayed launches can be ignored. */
    fun stamp(route: String, sentAtMs: Long): String = route + (if ('?' in route) "&" else "?") + "$SENT_AT_PARAM=$sentAtMs"

    /** True when [sentAtMs] is present and older than [maxAgeMs] relative to [nowMs]. */
    fun isExpired(sentAtMs: Long?, nowMs: Long, maxAgeMs: Long = MAX_LINK_AGE_MS): Boolean = sentAtMs != null && nowMs - sentAtMs > maxAgeMs

    /** Splits a route (with an optional query) into the plain route, [EntrySource], and send time. */
    fun parse(link: String): EntryLink {
        val q = link.indexOf('?')
        if (q < 0) return EntryLink(link, null)
        val params = link.substring(q + 1).split('&').filter { it.isNotEmpty() }
        val source = params.firstOrNull { it.startsWith("$PARAM=") }?.substringAfter('=')?.let(EntrySource::of)
        val sentAtMs = params.firstOrNull { it.startsWith("$SENT_AT_PARAM=") }?.substringAfter('=')?.toLongOrNull()?.takeIf { it > 0L }
        val rest = params.filterNot { it.startsWith("$PARAM=") || it.startsWith("$SENT_AT_PARAM=") }
        val path = link.substring(0, q)
        return EntryLink(if (rest.isEmpty()) path else path + "?" + rest.joinToString("&"), source, sentAtMs)
    }
}
