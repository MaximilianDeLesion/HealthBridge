package io.github.maximiliandelesion.healthbridge.sdkprobe

import io.github.maximiliandelesion.healthbridge.report.DeviceInfo
import io.github.maximiliandelesion.healthbridge.report.SamsungHealthInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SdkReportFormatterTest {

    private fun sample() = SdkProbeReport(
        appVersion = "0.2.0 (2)",
        generatedAtUtc = "2026-12-02T10:00:00Z",
        device = DeviceInfo("samsung", "SM-F971B", "17", 37),
        samsungHealth = SamsungHealthInfo(installed = true, versionName = "7.1.4", versionCode = 7140000),
        sdkIncluded = true,
        sdkVersion = "1.1.0",
        connection = SdkConnection(SdkConnectionStatus.CONNECTED, granted = listOf("EXERCISE", "SLEEP"), missing = listOf("STEPS")),
        scan = SdkScanResult(
            types = listOf(
                SdkTypeEntry("exercise", "Тренировки", SdkTypeStatus.HAS_DATA, 12, firstDate = "2026-01-01", lastDate = "2026-12-01",
                    origins = mapOf("com.sec.android.app.shealth" to 12)),
                SdkTypeEntry("steps", "Шаги (по дням)", SdkTypeStatus.NO_PERMISSION),
                SdkTypeEntry("nutrition", "Питание", SdkTypeStatus.ERROR, error = "HealthDataException ERR_INTERNAL_ERROR(1)"),
            ),
            sports = listOf(
                SportEntry("POOL_SWIMMING", 5, "2026-01-01", "2026-12-01", withSwimmingLog = 5, withSwimIntervals = 5,
                    swimIntervals = 120, swimIntervalGroups = 30, strokeTypes = listOf("FREESTYLE", "BREASTSTROKE"),
                    withPoolLength = 5, poolLengthUnits = listOf("meter"), withSwimTotals = 5, withHeartRate = 5),
            ),
        ),
    )

    @Test
    fun jsonRoundTrip() {
        val r = sample()
        assertEquals(r, SdkReportFormatter.fromJson(SdkReportFormatter.toJson(r)))
    }

    @Test
    fun textHasSwimDetailsAndStatuses() {
        val text = SdkReportFormatter.toClipboardText(sample())
        assertTrue(text.contains("POOL_SWIMMING: 5"))
        assertTrue(text.contains("стили FREESTYLE/BREASTSTROKE"))
        assertTrue(text.contains("отрезков 120"))
        assertTrue(text.contains("✗ Шаги"))
        assertTrue(text.contains("выдано 2 из 3"))
        assertTrue(text.contains("```json"))
    }

    @Test
    fun withoutSdkSaysSo() {
        val text = SdkReportFormatter.toText(sample().copy(sdkIncluded = false, connection = null, scan = null))
        assertTrue(text.contains("не включён в эту сборку"))
    }
}
