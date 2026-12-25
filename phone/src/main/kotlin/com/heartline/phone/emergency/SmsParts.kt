// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.emergency

private const val GSM_BASIC =
    "@£\$¥èéùìòÇ\nØø\rÅåΔ_ΦΓΛΩΠΨΣΘΞÆæßÉ !\"#¤%&'()*+,-./0123456789:;<=>?" +
        "¡ABCDEFGHIJKLMNOPQRSTUVWXYZÄÖÑÜ§¿abcdefghijklmnopqrstuvwxyzäöñüà"
private const val GSM_EXTENDED = "\u000C^{}\\[~]|€"

/**
 * Splits an SMS body by GSM 03.38 septets (160 single / 153 multipart) or UTF-16 code units
 * (70 single / 67 multipart) without querying SIM or telephony state, keeping surrogate pairs intact.
 */
internal fun smsParts(body: String): ArrayList<String> {
    require(body.isNotBlank())
    val gsm = body.all { it in GSM_BASIC || it in GSM_EXTENDED }
    fun cost(c: Char) = if (gsm && c in GSM_EXTENDED) 2 else 1
    val single = if (gsm) 160 else 70
    if (body.sumOf { cost(it) } <= single) return arrayListOf(body)
    val limit = if (gsm) 153 else 67
    val result = arrayListOf<String>()
    var start = 0
    var i = 0
    var used = 0
    while (i < body.length) {
        val width = Character.charCount(body.codePointAt(i))
        val units = if (width == 2) 2 else cost(body[i])
        if (used + units > limit) {
            result.add(body.substring(start, i))
            start = i
            used = 0
        }
        used += units
        i += width
    }
    result.add(body.substring(start))
    return result
}
