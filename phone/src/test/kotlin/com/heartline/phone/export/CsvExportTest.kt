// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Selin and Heartline contributors

package com.heartline.phone.export

import com.heartline.phone.data.HealthRecord
import com.heartline.phone.export.CsvFormat
import com.heartline.shared.model.EcgResult
import com.heartline.shared.model.RecordKind
import com.heartline.shared.model.RecordSummary
import com.heartline.shared.model.Symptom
import org.junit.Assert.assertEquals
import org.junit.Test

class CsvExportTest {
    private fun entity(kind: RecordKind, summary: RecordSummary) =
        HealthRecord("id", kind, 0, 0, 0, 0, summary)

    @Test
    fun rowsPerKind() {
        assertEquals(
            "1970-01-01T00:00:00Z,BLOOD_PRESSURE,118/76,mmHg,pulse=64",
            CsvFormat.row(entity(RecordKind.BLOOD_PRESSURE, RecordSummary.BloodPressure(118, 76, 64))),
        )
        assertEquals(
            "1970-01-01T00:00:00Z,ECG,72,bpm,result=SINUS_RHYTHM;symptoms=FATIGUE|DIZZINESS",
            CsvFormat.row(entity(RecordKind.ECG, RecordSummary.Ecg(72, EcgResult.SINUS_RHYTHM, 0f, listOf(Symptom.FATIGUE, Symptom.DIZZINESS)))),
        )
        assertEquals(5, CsvFormat.HEADER.split(',').size)
    }

    @Test
    fun valuesWithCommasAreQuoted() {
        val row = CsvFormat.row(entity(RecordKind.BODY_COMPOSITION, RecordSummary.BodyComposition(21.4f, null, null, null)))
        assertEquals(5, Regex(",(?=(?:[^\"]*\"[^\"]*\")*[^\"]*$)").split(row).size)
    }

    @Test
    fun enrichedFieldsAppearWhenPresent() {
        val hrDominatedRow = CsvFormat.row(
            entity(
                RecordKind.BLOOD_PRESSURE,
                RecordSummary.BloodPressure(
                    systolic = 182,
                    diastolic = 122,
                    pulse = 94,
                    uncertainty = 9,
                    beyondCalibration = true,
                    confirmed = true,
                    heartRateDominated = true
                )
            ).copy(id = "demo-bp1")
        )
        assertEquals(
            "1970-01-01T00:00:00Z,BLOOD_PRESSURE,182/122,mmHg," +
                "pulse=94;uncertainty=9;beyond_calibration=true;confirmed=true;" +
                "heart_rate_dominated=true;demo=true",
            hrDominatedRow
        )
        val severeRow = CsvFormat.row(
            entity(RecordKind.BLOOD_PRESSURE, RecordSummary.BloodPressure(182, 122, 74))
        )
        assertEquals(
            "1970-01-01T00:00:00Z,BLOOD_PRESSURE,182/122,mmHg,pulse=74;safety=VERY_HIGH",
            severeRow
        )
        val spo2Row = CsvFormat.row(
            entity(RecordKind.SPO2, RecordSummary.Spo2(96, 68, lowConfidence = true))
        )
        assertEquals(
            "1970-01-01T00:00:00Z,SPO2,96,%,heart_rate=68;low_confidence=true",
            spo2Row
        )
    }

    @Test
    fun sleepRowsAppearInBackgroundExport() {
        val bout = com.heartline.shared.sleep.SleepBout(
            startMs = 0L,
            endMs = 25_200_000L,
            asleepMs = 24_600_000L,
            awakeMs = 600_000L,
            wakeupCount = 1,
            segments = emptyList(),
            precision = com.heartline.shared.sleep.SleepPrecision.EXACT,
        )
        val rows = CsvFormat.backgroundRows(
            com.heartline.phone.data.BackgroundAll(
                sleep = listOf(com.heartline.shared.sleep.SleepDay(1L, main = bout)),
            ),
        )
        assertEquals(1, rows.size)
        assertEquals(
            "1970-01-01T00:00:00Z,SLEEP,410,min,source=background;kind=main;end_utc=1970-01-01T07:00:00Z;awake_min=10;wakeups=1;precision=exact",
            rows.single().second,
        )
    }

    @Test
    fun escapeNeutralizesFormulaPrefixesWhilePreservingNegativeNumbers() {
        assertEquals("'=CMD()", CsvFormat.escape("=CMD()"))
        assertEquals("'+1+1", CsvFormat.escape("+1+1"))
        assertEquals("'-1+1", CsvFormat.escape("-1+1"))
        assertEquals("'@SUM(A1)", CsvFormat.escape("@SUM(A1)"))
        assertEquals("'\tfoo", CsvFormat.escape("\tfoo"))
        assertEquals("\"'\rfoo\"", CsvFormat.escape("\rfoo"))
        assertEquals("-0.5", CsvFormat.escape("-0.5"))
        assertEquals("\"'=1,2\"", CsvFormat.escape("=1,2"))
    }
}
