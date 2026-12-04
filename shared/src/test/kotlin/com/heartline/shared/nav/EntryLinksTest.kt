// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.shared.nav

import com.heartline.shared.nav.EntryLink
import com.heartline.shared.nav.EntryLinks
import com.heartline.shared.nav.EntrySource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EntryLinksTest {
    @Test
    fun taggedRoutesRoundTrip() {
        val link = EntryLinks.tag("blood_pressure", EntrySource.WIDGET)
        assertEquals("blood_pressure?src=widget", link)
        assertEquals(EntryLink("blood_pressure", EntrySource.WIDGET), EntryLinks.parse(link))
        assertTrue(EntryLinks.parse(link).external)
    }

    @Test
    fun otherQueryParametersAreKept() {
        val link = EntryLinks.tag("quick/SPO2?start=1", EntrySource.TILE)
        assertEquals(EntryLink("quick/SPO2?start=1", EntrySource.TILE), EntryLinks.parse(link))
    }

    @Test
    fun plainRoutesAreInternal() {
        assertFalse(EntryLinks.parse("ecg").external)
        assertEquals(EntryLink("metric/SPO2", null), EntryLinks.parse("metric/SPO2?src=unknown"))
    }

    @Test
    fun stampAndParsePreservesRouteParamsAndSource() {
        val plain = EntryLinks.stamp("ecg", 1_000L)
        assertEquals("ecg?ts=1000", plain)
        assertEquals(EntryLink("ecg", null, 1_000L), EntryLinks.parse(plain))

        val withQuery = EntryLinks.stamp("remote/SPO2?session=s1&round=2", 5_500L)
        assertEquals("remote/SPO2?session=s1&round=2&ts=5500", withQuery)
        assertEquals(EntryLink("remote/SPO2?session=s1&round=2", null, 5_500L), EntryLinks.parse(withQuery))

        val taggedAndStamped = EntryLinks.tag(withQuery, EntrySource.NOTIFICATION)
        assertEquals(EntryLink("remote/SPO2?session=s1&round=2", EntrySource.NOTIFICATION, 5_500L), EntryLinks.parse(taggedAndStamped))
    }

    @Test
    fun expiryRespectsBoundaryAndClockSkew() {
        assertFalse(EntryLinks.isExpired(null, 100_000L))
        assertFalse(EntryLinks.isExpired(1_000L, 61_000L))
        assertTrue(EntryLinks.isExpired(1_000L, 61_001L))
        assertFalse(EntryLinks.isExpired(10_000L, 5_000L))
    }
}
