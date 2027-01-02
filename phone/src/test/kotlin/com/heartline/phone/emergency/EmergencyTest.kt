// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.emergency

import android.content.Context
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.heartline.shared.hr.AlertKind
import com.heartline.shared.hr.HealthAlert
import com.heartline.shared.hr.HeartTrend
import com.heartline.shared.hr.VitalAlert
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

@RunWith(AndroidJUnit4::class)
class EmergencyTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun carrierErrorDetailStillCountsAsFailure() {
        val noService = carrierFailureCode(android.telephony.SmsManager.RESULT_ERROR_NO_SERVICE)
        val receipt = EmergencyReceipt("alert", "first", 0, noService)
        assertEquals(DeliveryState.FAILED_NO_SERVICE, noService)
        assertEquals(EmergencyPhase.FAILED, deliveryState(listOf(receipt)))
        assertEquals(
            EmergencyPhase.PARTIAL,
            deliveryState(listOf(receipt, receipt.copy(person = "second", status = DeliveryState.SENT))),
        )
        // Legacy stored English strings still count as failures.
        assertTrue(EmergencyReceipt("alert", "first", 0, "Failed · No mobile service").isFailed())
    }

    @Test
    fun pickerRemovesDirectionMarksAndNormalizesPersianDigits() {
        assertEquals("+98 912", normalizeDigits("\u200f+۹۸\u00a0۹۱۲\u200e"))
    }

    @Test
    fun smsSegmentationDoesNotNeedTelephonyOrSimAccess() {
        assertEquals(1, smsParts("A".repeat(160)).size)
        assertEquals(2, smsParts("A".repeat(161)).size)
        assertEquals(2, smsParts("^".repeat(81)).size)
        assertEquals(1, smsParts("ش".repeat(70)).size)
        assertEquals(2, smsParts("ش".repeat(71)).size)
        assertEquals(1, smsParts("心".repeat(70)).size)
        assertEquals(2, smsParts("心".repeat(71)).size)
        val mixed = "心".repeat(66) + "📍" + "求助 Heartline ".repeat(20)
        val parts = smsParts(mixed)
        assertEquals(mixed, parts.joinToString(""))
        assertTrue(parts.all { it.length <= 67 && !it.last().isHighSurrogate() && !it.first().isLowSurrogate() })
    }

    @Test
    fun manualTestIsPrivateAndDoesNotEnableSafeBroadcast() {
        val test = EmergencyEpisode("event", 1L, listOf(Signal(Trigger.TEST)), EmergencyPhase.MANUAL_ONLY, "a", 60L, 7, EmergencyOrigin.PHONE)
        assertTrue(test.isTest())
        assertTrue(test.canDraft())
        assertFalse(test.canPrepare())
        assertFalse(test.copy(signals = listOf(Signal(Trigger.SAFE))).canDraft())
        val copy = context.resolveSmsCopy(SMS_LANG_EN)
        val text = formatEmergencyMessage(copy, Contact(), Fields(name = true, note = "secret"), test.signals, 1L, "person", 22, null)
        assertFalse(text.contains("secret"))
        assertFalse(text.contains("person"))
        assertTrue(text.contains("TEST ONLY"))
    }

    private fun localizedContext(tag: String): Context {
        val cfg = Configuration(context.resources.configuration).apply {
            setLocale(Locale.forLanguageTag(tag))
        }
        return context.createConfigurationContext(cfg)
    }

    @Test
    fun confirmedAlertsHaveAnIndependentCooldownAndRequireTheOriginalSettings() {
        val p = Protection(enabled = true, contacts = listOf(Contact()), triggers = setOf(Trigger.HIGH))
        val e = EmergencyEpisode(
            id = "event",
            at = 1L,
            signals = listOf(Signal(Trigger.HIGH)),
            phase = EmergencyPhase.SUBMITTED,
            revision = p.revision,
            due = 60L,
            boot = 7,
            origin = EmergencyOrigin.HEALTH_ALERT,
        )
        assertTrue(e.eligible(p, 7))
        assertFalse(e.eligible(p, 8))
        assertFalse(e.eligible(p.copy(revision = "changed"), 7))
        assertFalse(e.eligible(p.copy(enabled = false), 7))
        assertFalse(e.copy(signals = listOf(Signal(Trigger.TEST))).eligible(p, 7))
        assertTrue(e.blocks(Trigger.HIGH))
        assertFalse(e.blocks(Trigger.LOW))
        for (status in listOf(EmergencyPhase.FAILED, EmergencyPhase.CANCELLED, EmergencyPhase.EXPIRED, EmergencyPhase.MANUAL_ONLY, EmergencyPhase.UNAVAILABLE)) {
            assertFalse(e.copy(phase = status).blocks(Trigger.HIGH))
        }
    }

    @Test
    fun threeRecipientsAndMultipleSegmentsDoNotImplyDelivery() {
        val parts = listOf("a", "b", "c").flatMap { id -> (0..2).map { EmergencyReceipt("event", id, it, DeliveryState.DELIVERED) } }
        assertEquals(EmergencyPhase.DELIVERED, deliveryState(parts))
        assertEquals(DeliveryState.SUBMITTED, deliveryState(parts + EmergencyReceipt("event", "a", 3, DeliveryState.SUBMITTED)))
        assertEquals(EmergencyPhase.PARTIAL, deliveryState(parts + EmergencyReceipt("event", "a", 3, DeliveryState.FAILED)))
        assertEquals(EmergencyPhase.FAILED, deliveryState(parts.map { it.copy(status = DeliveryState.FAILED) }))
        assertEquals(EmergencyPhase.UNKNOWN, deliveryState(emptyList()))
        assertEquals("+989123456789", normalizeDigits("+۹۸۹۱۲٣٤٥٦٧٨٩"))
    }

    @Test
    fun deadlineCannotSendTooSoonOrAfterReboot() {
        assertFalse(validDeadline(boot = 3, currentBoot = 3, remaining = 1L, early = false))
        assertTrue(validDeadline(boot = 3, currentBoot = 3, remaining = 0L, early = false))
        assertTrue(validDeadline(boot = 3, currentBoot = 3, remaining = 59_000L, early = true))
        assertFalse(validDeadline(boot = 3, currentBoot = 4, remaining = 0L, early = false))
        assertTrue(validDeadline(boot = 3, currentBoot = 3, remaining = -15_000L, early = false))
        assertTrue(validDeadline(boot = 3, currentBoot = 3, remaining = -30_000L, early = false))
        assertFalse(validDeadline(boot = 3, currentBoot = 3, remaining = -30_001L, early = false))
        assertFalse(validDeadline(boot = -1, currentBoot = -1, remaining = 0L, early = false))
    }

    @Test
    fun allPartsMustArriveBeforeShowingDelivered() {
        val first = EmergencyReceipt("event", "person", 0, DeliveryState.DELIVERED)
        for (status in listOf(DeliveryState.FAILED, DeliveryState.UNKNOWN, DeliveryState.SENT, DeliveryState.DELIVERED)) {
            assertEquals(
                status,
                combinedStatus(listOf(first, first.copy(part = 1, status = status))),
            )
        }
    }

    private val alert = HealthAlert("watch", AlertKind.HIGH_HEART_RATE, 1_000_000L, 141, threshold = 120)

    @Test
    fun onlyEligibleFreshAlerts() {
        assertEquals(Trigger.HIGH, alert.signal(alert.atMs)?.kind)
        assertEquals(
            Trigger.LOW,
            alert.copy(kind = AlertKind.LOW_HEART_RATE, bpm = 39).signal(alert.atMs)?.kind,
        )
        assertEquals(Trigger.HIGH, alert.signal(alert.atMs - 5_000L)?.kind)
        assertEquals(Trigger.HIGH, alert.signal(alert.atMs - 10_000L)?.kind)
        assertNull(alert.signal(alert.atMs + 120_001L))
        assertNull(alert.signal(alert.atMs - 10_001L))
        assertNull(alert.copy(kind = AlertKind.IRREGULAR_RHYTHM).signal(alert.atMs))
        assertNull(alert.copy(trend = HeartTrend.ELEVATED_RESTING).signal(alert.atMs))
        for (vital in VitalAlert.entries) {
            val result = alert.copy(vital = vital, value = 88f).signal(alert.atMs)
            if (vital == VitalAlert.SPO2_LOW) {
                assertEquals(Trigger.OXYGEN, result?.kind)
            } else {
                assertNull(result)
            }
        }
        assertNull(alert.copy(bpRecordId = "r").signal(alert.atMs))
        assertEquals(
            Trigger.PRESSURE,
            alert.copy(bpRecordId = "r", bpSystolic = 80, bpDiastolic = 51).signal(alert.atMs)?.kind,
        )
    }

    @Test
    fun recipientPrivacyAndLocalizedSmsCopy() {
        val fields = Fields(age = true, location = true, value = true, link = true)
        val point = Point("1.234,2.345", 0L, 30)
        val signals = listOf(Signal(Trigger.OXYGEN, "88%"))

        val enCopy = context.resolveSmsCopy(SMS_LANG_EN)
        val visibleEn = formatEmergencyMessage(enCopy, Contact(smsLanguage = SMS_LANG_EN), fields, signals, 0L, "Alex", 34, point)
        assertTrue("I may need help. Please call me now." in visibleEn)
        assertTrue("This is Alex. I may need help." in visibleEn)
        assertTrue("Age 34" in visibleEn)
        assertTrue("Reading: 88%" in visibleEn)
        assertTrue("maps.google.com" in visibleEn)
        assertTrue(visibleEn.endsWith("Sent manually via Heartline"))
        val shortSos = formatEmergencyMessage(enCopy, Contact(smsLanguage = SMS_LANG_EN), Fields(name = true), listOf(Signal(Trigger.SOS)), 0L, "Alex")
        val shortSafe = formatEmergencyMessage(enCopy, Contact(smsLanguage = SMS_LANG_EN), Fields(name = true), listOf(Signal(Trigger.SAFE)), 0L, "Alex")
        assertEquals(1, smsParts(shortSos).size)
        assertEquals(1, smsParts(shortSafe).size)

        val pressureEn = formatEmergencyMessage(enCopy, Contact(smsLanguage = SMS_LANG_EN), fields, listOf(Signal(Trigger.PRESSURE, "80/51")), 0L)
        assertTrue("Estimated 80/51" in pressureEn)

        val noLocation = formatEmergencyMessage(enCopy, Contact(smsLanguage = SMS_LANG_EN), fields, signals, 0L)
        assertFalse("maps.google.com" in noLocation)

        val testMsg = formatEmergencyMessage(enCopy, Contact(smsLanguage = SMS_LANG_EN), fields, listOf(Signal(Trigger.TEST)), 0L, "Alex")
        assertFalse("Alex" in testMsg)
        assertTrue("TEST ONLY" in testMsg)

        val zhCopy = context.resolveSmsCopy(SMS_LANG_ZH_CN)
        val maskedZh = formatEmergencyMessage(
            copy = zhCopy,
            contact = Contact(fields = Fields(name = false, time = false), smsLanguage = SMS_LANG_ZH_CN),
            defaults = fields,
            signals = signals,
            at = 0L,
            name = "Alex",
            age = 34,
            point = point,
        )
        assertEquals("我可能需要帮助，请立即联系我。\n通过 Heartline 手动发送", maskedZh)

        val autoEn = formatEmergencyMessage(
            copy = localizedContext("en").resolveSmsCopy(SMS_LANG_AUTO),
            contact = Contact(fields = Fields(name = false, time = false), smsLanguage = SMS_LANG_AUTO),
            defaults = fields,
            signals = signals,
            at = 0L,
        )
        assertEquals("I may need help. Please call me now.\nSent manually via Heartline", autoEn)

        val autoZh = formatEmergencyMessage(
            copy = localizedContext("zh-CN").resolveSmsCopy(SMS_LANG_AUTO),
            contact = Contact(fields = Fields(name = false, time = false), smsLanguage = SMS_LANG_AUTO),
            defaults = fields,
            signals = signals,
            at = 0L,
        )
        assertEquals("我可能需要帮助，请立即联系我。\n通过 Heartline 手动发送", autoZh)

        assertFalse(Protection().ready)
    }

    @Test
    fun emergencyBackAndLocationChoices() {
        assertEquals(
            com.heartline.phone.ui.emergency.EmergencyPage.CONTACTS,
            com.heartline.phone.ui.emergency.EmergencyPage.CONTACT.parent,
        )
        assertEquals(
            com.heartline.phone.ui.emergency.EmergencyPage.PRACTICE,
            com.heartline.phone.ui.emergency.EmergencyPage.EXPLORE.parent,
        )
        for (page in com.heartline.phone.ui.emergency.EmergencyPage.entries) {
            assertEquals(com.heartline.phone.ui.emergency.EmergencyPage.HUB, page.parent.parent)
        }
        val p = Protection(contacts = listOf(Contact()), defaults = Fields(link = true))
        assertTrue(p.locationSelected())
        assertFalse(p.copy(contacts = listOf(Contact(active = false))).locationSelected())
        assertFalse(p.copy(contacts = listOf(Contact(fields = Fields()))).locationSelected())
    }

    @Test
    fun locationBalancesPrecisionAndAge() {
        val gps = Point("1,2", 399_000L, 12)
        val coarse = Point("3,4", 400_000L, 400)
        assertEquals(gps, listOf(coarse, gps, gps.copy(at = 0L), gps.copy(at = 400_001L)).bestFix(400_000L))
        assertEquals(coarse, listOf(coarse, gps.copy(at = 100_000L)).bestFix(400_000L))
        assertTrue(gps.copy(at = 400_001L).improves(coarse))
        assertFalse(gps.copy(at = 400_001L, accuracy = 51).improves(coarse))
        assertFalse(gps.improves(coarse))
        assertNull(listOf(gps.copy(accuracy = 0)).bestFix(400_000L))
    }

    @Test
    fun staleMovingAndUnreliablePositionsNeverWin() {
        val now = 200_000L
        val tick = 50_000L
        val freshSlow = Point("1,2", at = now - 2_000L, accuracy = 18, elapsed = tick - 2_000L, speed = 1.0)
        val stale = Point("3,4", at = now - 10_000L, accuracy = 5, elapsed = tick - 120_001L, speed = 0.0)
        val moving = Point("5,6", at = now - 10_000L, accuracy = 5, elapsed = tick - 10_000L, speed = 20.0)
        val invalidSpeed = Point("7,8", at = now - 1_000L, accuracy = 4, elapsed = tick - 1_000L, speed = Double.NaN)
        val excessiveSpeed = Point("9,10", at = now - 1_000L, accuracy = 4, elapsed = tick - 1_000L, speed = 121.0)
        val unreliable = Point("11,12", at = now - 1_000L, accuracy = 501, elapsed = tick - 1_000L, speed = 0.0)
        val future = Point("13,14", at = now, accuracy = 4, elapsed = tick + 1L, speed = 0.0)
        assertEquals(
            freshSlow,
            listOf(stale, moving, invalidSpeed, excessiveSpeed, unreliable, future, freshSlow).bestFix(now, tick),
        )
        assertNull(listOf(stale, moving, invalidSpeed, excessiveSpeed, unreliable, future).bestFix(now, tick))
        // Age <= 5s tolerates moving fix, but age > 5s rejects if displacement exceeds 150m.
        assertTrue(moving.copy(elapsed = tick - 4_000L).usable(now, tick))
        assertFalse(moving.usable(now, tick))
        // Monotonic elapsed ordering governs improves() when both points carry elapsed.
        val prev = Point("1,2", at = now, accuracy = 60, elapsed = 10_000L)
        assertFalse(Point("1,2", at = now + 5_000L, accuracy = 10, elapsed = 9_999L).improves(prev))
        assertTrue(Point("1,2", at = now - 5_000L, accuracy = 10, elapsed = 10_001L).improves(prev))
        assertTrue(Point("1,2", at = now, accuracy = 45, elapsed = 10_001L, source = Point.SOURCE_WATCH).improves(prev))
    }

    @Test
    fun locationUpdatesRequirePositiveConfirmationOfEveryPart() {
        assertFalse(emptyList<EmergencyReceipt>().confirmedForUpdate())
        val sent0 = EmergencyReceipt("e", "p", 0, DeliveryState.SENT)
        val delivered1 = EmergencyReceipt("e", "p", 1, DeliveryState.DELIVERED)
        assertTrue(listOf(sent0, delivered1).confirmedForUpdate())
        assertFalse(listOf(sent0, delivered1.copy(status = DeliveryState.SUBMITTED)).confirmedForUpdate())
        assertFalse(listOf(sent0, delivered1.copy(status = DeliveryState.UNKNOWN)).confirmedForUpdate())
        assertFalse(listOf(sent0, delivered1.copy(status = DeliveryState.FAILED)).confirmedForUpdate())
        assertFalse(listOf(sent0.copy(part = -1), delivered1).confirmedForUpdate())
    }

    @Test
    fun watchFixMustMatchFreshRequestAndValidCoordinates() {
        val now = 1_000_000L
        val tick = 500_000L
        val valid = parseWatchPoint("req-1|${now - 2_000L}|-6.2088|106.8456|14", "req-1", now, tick)
        assertEquals(Point.SOURCE_WATCH, valid?.source)
        assertEquals("-6.2088,106.8456", valid?.coordinates)
        assertEquals(14, valid?.accuracy)
        assertEquals(tick - 2_000L, valid?.elapsed)

        assertNull(parseWatchPoint("req-2|${now - 2_000L}|-6.2|106.8|14", "req-1", now, tick))
        assertNull(parseWatchPoint("req-1|${now - 15_001L}|-6.2|106.8|14", "req-1", now, tick))
        assertNull(parseWatchPoint("req-1|${now + 2_001L}|-6.2|106.8|14", "req-1", now, tick))
        assertNull(parseWatchPoint("req-1|${now - 1_000L}|91.0|106.8|14", "req-1", now, tick))
        assertNull(parseWatchPoint("req-1|${now - 1_000L}|-6.2|181.0|14", "req-1", now, tick))
        assertNull(parseWatchPoint("req-1|${now - 1_000L}|NaN|106.8|14", "req-1", now, tick))
        assertNull(parseWatchPoint("req-1|${now - 1_000L}|-6.2|106.8|0", "req-1", now, tick))
        assertNull(parseWatchPoint("req-1|${now - 1_000L}|-6.2|106.8|501", "req-1", now, tick))
        assertNull(parseWatchPoint("req-1|${now - 1_000L}|-6.2|106.8", "req-1", now, tick))
    }

    @Test
    fun allMessageStylesRespectRecipientChoicesAndTestPrivacy() {
        val enCopy = context.resolveSmsCopy(SMS_LANG_EN)
        val zhCopy = context.resolveSmsCopy(SMS_LANG_ZH_CN)
        val point = Point("1.23,4.56", at = 1_000L, accuracy = 15, source = Point.SOURCE_WATCH)
        val signals = listOf(Signal(Trigger.HIGH, "148 bpm"))

        for (style in SmsStyle.entries) {
            val fields = Fields(name = true, age = true, time = true, type = true, value = true, location = true, link = true, assessment = true, note = "TopSecretNote", style = style)
            val enMsg = formatEmergencyMessage(enCopy, Contact(smsLanguage = SMS_LANG_EN), fields, signals, 1_000L, "Alex", 31, point, now = 1_500L)
            val zhMsg = formatEmergencyMessage(zhCopy, Contact(smsLanguage = SMS_LANG_ZH_CN), fields, signals, 1_000L, "Alex", 31, point, now = 1_500L)

            assertTrue("Watch" in enMsg && "1.23,4.56" in enMsg && "maps.google.com" in enMsg)
            assertTrue("手表" in zhMsg && "1.23,4.56" in zhMsg && "maps.google.com" in zhMsg)

            if (style == SmsStyle.Essential) {
                assertFalse("148 bpm" in enMsg || "TopSecretNote" in enMsg || "Age 31" in enMsg)
                assertFalse("148 bpm" in zhMsg || "TopSecretNote" in zhMsg || "31 岁" in zhMsg)
            } else {
                assertTrue("148 bpm" in enMsg && "TopSecretNote" in enMsg && "Age 31" in enMsg)
                assertTrue("148 bpm" in zhMsg && "TopSecretNote" in zhMsg && "31 岁" in zhMsg)
            }
            if (style == SmsStyle.Detailed) {
                assertTrue("emergency services" in enMsg)
                assertTrue("当地急救服务" in zhMsg)
            } else {
                assertFalse("emergency services" in enMsg)
                assertFalse("当地急救服务" in zhMsg)
            }

            val testEn = formatEmergencyMessage(enCopy, Contact(smsLanguage = SMS_LANG_EN), fields, listOf(Signal(Trigger.TEST)), 1_000L, "Alex", 31, point)
            val testZh = formatEmergencyMessage(zhCopy, Contact(smsLanguage = SMS_LANG_ZH_CN), fields, listOf(Signal(Trigger.TEST)), 1_000L, "Alex", 31, point)
            assertFalse("Alex" in testEn || "TopSecretNote" in testEn || "maps.google.com" in testEn)
            assertFalse("Alex" in testZh || "TopSecretNote" in testZh || "maps.google.com" in testZh)
        }
    }

    @Test
    fun sosHasOneTimeAndPrivateLocationUpdate() {
        val f = Fields(link = true, type = true, note = "private")
        val pt = Point("1,2", 0L, 400)

        val enCopy = context.resolveSmsCopy(SMS_LANG_EN)
        val enBody = formatEmergencyMessage(enCopy, Contact(smsLanguage = SMS_LANG_EN), f, listOf(Signal(Trigger.SOS)), 0L, point = pt, now = 120_000L)
        assertEquals(1, Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}").findAll(enBody).count())
        assertFalse("Request for help" in enBody)
        assertTrue(enBody.endsWith("Sent manually via Heartline"))
        assertTrue(" (low accuracy)" in enBody && "2 min ago" in enBody)
        val enUpdate = formatEmergencyMessage(enCopy, Contact(smsLanguage = SMS_LANG_EN), f, emptyList(), 0L, "Alex", 21, pt, automatic = true, update = true)
        assertFalse("private" in enUpdate || "Alex" in enUpdate)
        assertTrue(enUpdate.endsWith("Sent automatically by Heartline"))

        val zhCopy = context.resolveSmsCopy(SMS_LANG_ZH_CN)
        val zhBody = formatEmergencyMessage(zhCopy, Contact(smsLanguage = SMS_LANG_ZH_CN), f, listOf(Signal(Trigger.SOS)), 0L, point = pt, now = 120_000L)
        assertEquals(1, Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}").findAll(zhBody).count())
        assertFalse("请求帮助" in zhBody)
        assertTrue(zhBody.endsWith("通过 Heartline 手动发送"))
        assertTrue("精度较低" in zhBody && "2 分钟前" in zhBody)
        val zhUpdate = formatEmergencyMessage(zhCopy, Contact(smsLanguage = SMS_LANG_ZH_CN), f, emptyList(), 0L, "Alex", 21, pt, automatic = true, update = true)
        assertFalse("private" in zhUpdate || "Alex" in zhUpdate)
        assertTrue(zhUpdate.endsWith("由 Heartline 自动发送"))

        assertFalse(f.followUp)
        val locEpisode = EmergencyEpisode(
            id = "location-1",
            at = 1L,
            signals = listOf(Signal(Trigger.SOS)),
            phase = EmergencyPhase.SUBMITTING,
            revision = "rev",
            due = 0L,
            boot = 0,
            origin = EmergencyOrigin.LOCATION_UPDATE,
        )
        assertFalse(locEpisode.canPrepare())
        assertFalse(locEpisode.canDraft())
    }

    @Test(expected = kotlinx.coroutines.CancellationException::class)
    fun leavingSettingsIsNotAnUnlockFailure() {
        contactFailureRes(kotlinx.coroutines.CancellationException())
    }

    @Test
    fun damagedRecordsCannotPrepareMessages() {
        val emptyEpisode = EmergencyEpisode(
            id = "event",
            at = 1L,
            signals = emptyList(),
            phase = EmergencyPhase.MANUAL_ONLY,
            revision = "rev",
            due = 0L,
            boot = 0,
            origin = EmergencyOrigin.HEALTH_ALERT,
        )
        assertFalse(emptyEpisode.canPrepare())
        assertFalse(emptyEpisode.canDraft())
        val testEpisode = emptyEpisode.copy(signals = listOf(Signal(Trigger.TEST)))
        assertFalse(testEpisode.canPrepare())
        assertTrue(testEpisode.canDraft())
        val safeEpisode = emptyEpisode.copy(signals = listOf(Signal(Trigger.SAFE)))
        assertFalse(safeEpisode.canPrepare())
        assertFalse(safeEpisode.canDraft())
        org.junit.Assert.assertThrows(InvalidContactData::class.java) { Vault.open(ByteArray(12)) }
        assertTrue(contactFailureRes(MissingContactKey()) != com.heartline.phone.R.string.emergency_err_unlock_device)
    }

    @Test
    fun countdownRoundsUpAndNeverRunsPastTheDeadline() {
        assertEquals(60L, com.heartline.phone.ui.emergency.secondsLeft(61_000L, 0L))
        assertEquals(60L, com.heartline.phone.ui.emergency.secondsLeft(60_000L, 1L))
        assertEquals(1L, com.heartline.phone.ui.emergency.secondsLeft(60_000L, 59_999L))
        assertEquals(0L, com.heartline.phone.ui.emergency.secondsLeft(60_000L, 60_000L))
        assertEquals(0L, com.heartline.phone.ui.emergency.secondsLeft(60_000L, 90_000L))
    }
}
