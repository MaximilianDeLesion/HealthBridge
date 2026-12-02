package io.github.maximiliandelesion.healthbridge.report

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class ReportFormatterTest {

    private fun sampleReport(scanned: Boolean = true) = CatalogReport(
        appVersion = "0.1.0 (1)",
        generatedAtUtc = "2026-12-02T10:00:00Z",
        device = DeviceInfo("samsung", "SM-F971B", "17", 37),
        healthConnect = HealthConnectInfo(
            status = HcStatus.AVAILABLE,
            packages = mapOf("com.google.android.healthconnect.controller" to "2026.11"),
            features = mapOf("READ_HEALTH_DATA_IN_BACKGROUND" to true, "READ_HEALTH_DATA_HISTORY" to true),
            backgroundReadGranted = true,
            historyReadGranted = false,
        ),
        samsungHealth = SamsungHealthInfo(
            installed = true,
            versionName = "6.31.0.012",
            versionCode = 6310012,
            enabled = true,
            meetsDataSdkMinVersion = true,
        ),
        scanned = scanned,
        types = if (!scanned) emptyList() else listOf(
            TypeEntry(
                id = "ExerciseSession", title = "Тренировки", category = Category.WORKOUTS, expected = true,
                status = TypeStatus.HAS_DATA, permissionGranted = true, records = 152,
                firstDate = "2023-04-01", lastDate = "2026-12-01",
                origins = mapOf("com.sec.android.app.shealth" to 150L, "com.example.other" to 2L),
                details = mapOf("withLaps" to 3L, "withSegments" to 40L),
            ),
            TypeEntry(
                id = "HeartRate", title = "Пульс", category = Category.HEART, expected = true,
                status = TypeStatus.HAS_DATA, permissionGranted = true, records = 1_000_000, truncated = true,
                firstDate = "2022-01-01", lastDate = "2026-12-02",
            ),
            TypeEntry(
                id = "BloodGlucose", title = "Глюкоза", category = Category.OTHER, expected = true,
                status = TypeStatus.NO_DATA, permissionGranted = true, records = 0,
            ),
            TypeEntry(
                id = "Weight", title = "Вес", category = Category.BODY, expected = true,
                status = TypeStatus.NO_PERMISSION, permissionGranted = false,
            ),
            TypeEntry(
                id = "SkinTemperature", title = "Температура кожи", category = Category.BODY, expected = false,
                status = TypeStatus.NOT_SUPPORTED,
            ),
            TypeEntry(
                id = "Nutrition", title = "Питание", category = Category.NUTRITION, expected = true,
                status = TypeStatus.ERROR, permissionGranted = true, error = "SecurityException",
            ),
        ),
    )

    @Test
    fun textContainsDeviceVersionsAndSummary() {
        val text = ReportFormatter.toText(sampleReport())
        assertTrue(text.contains("samsung SM-F971B · Android 17 (API 37)"))
        assertTrue(text.contains("Health Connect: доступен"))
        assertTrue(text.contains("com.google.android.healthconnect.controller 2026.11"))
        assertTrue(text.contains("чтение в фоне: разрешение выдано"))
        assertTrue(text.contains("история старше 30 дней: разрешение не выдано"))
        assertTrue(text.contains("Samsung Health: установлен 6.31.0.012 (код 6310012)"))
        assertTrue(text.contains("≥ 6.30.2: подходит"))
        assertTrue(text.contains("Data SDK: не проверялся"))
        assertTrue(text.contains("есть данные — 2 из 6"))
    }

    @Test
    fun typeLinesShowStatusCountPeriodAndOrigins() {
        val text = ReportFormatter.toText(sampleReport())
        assertTrue(
            text.contains(
                "✓ Тренировки* (ExerciseSession): 152 зап., 2023-04-01 … 2026-12-01; с кругами 3, с отрезками 40; " +
                    "источники: com.sec.android.app.shealth 150, com.example.other 2"
            )
        )
        assertTrue(text.contains("✓ Пульс* (HeartRate): 1000000+ зап., 2022-01-01 … 2026-12-02"))
        assertTrue(text.contains("○ Глюкоза* (BloodGlucose): нет записей"))
        assertTrue(text.contains("✗ Вес* (Weight): нет разрешения"))
        assertTrue(text.contains("— Температура кожи (SkinTemperature): не поддерживается"))
        assertTrue(text.contains("! Питание* (Nutrition): ошибка чтения SecurityException"))
    }

    @Test
    fun categoriesFollowA4OrderAndEmptyOnesAreSkipped() {
        val text = ReportFormatter.toText(sampleReport())
        val order = listOf("[Тренировки]", "[Пульс]", "[Тело]", "[Питание]", "[Прочее]").map { text.indexOf(it) }
        assertTrue(order.all { it >= 0 })
        assertEquals(order.sorted(), order)
        assertFalse(text.contains("[Сон]"))
        assertFalse(text.contains("[Активность]"))
    }

    @Test
    fun notScannedReportSaysCatalogNotBuilt() {
        val text = ReportFormatter.toText(sampleReport(scanned = false))
        assertTrue(text.endsWith("Каталог типов не построен."))
        assertFalse(text.contains("Типы данных"))
    }

    @Test
    fun samsungHealthNotInstalled() {
        val report = sampleReport().copy(samsungHealth = SamsungHealthInfo(installed = false))
        val text = ReportFormatter.toText(report)
        assertTrue(text.contains("Samsung Health: не установлен"))
        assertFalse(text.contains("для Data SDK нужна версия"))
    }

    @Test
    fun jsonRoundTrip() {
        val report = sampleReport()
        assertEquals(report, ReportFormatter.fromJson(ReportFormatter.toJson(report)))
    }

    @Test
    fun jsonHasOnlyAllowedKeys() {
        // Страховка приватности: в отчёт не должно попасть новых полей (например, значений) незаметно.
        val root = Json.parseToJsonElement(ReportFormatter.toJson(sampleReport())).jsonObject
        assertEquals(
            setOf(
                "reportVersion", "appVersion", "generatedAtUtc", "device", "healthConnect",
                "samsungHealth", "scanned", "types",
            ),
            root.keys,
        )
        assertEquals(setOf("manufacturer", "model", "androidRelease", "sdkInt"), root.obj("device").keys)
        val typeKeys = root["types"]!!.jsonArray.flatMap { it.jsonObject.keys }.toSet()
        assertEquals(
            setOf(
                "id", "title", "category", "expected", "status", "permissionGranted", "records",
                "firstDate", "lastDate", "truncated", "origins", "details", "error",
            ),
            typeKeys,
        )
    }

    @Test
    fun clipboardTextHasTextAndJsonBlock() {
        val clip = ReportFormatter.toClipboardText(sampleReport())
        assertTrue(clip.startsWith("HealthBridge — отчёт каталога данных (этап 0)"))
        assertTrue(clip.contains("```json\n{\"reportVersion\":1,"))
        assertTrue(clip.trimEnd().endsWith("```"))
    }

    @Test
    fun utcDateUsesUtcNotLocalZone() {
        assertEquals("2026-12-01", ReportFormatter.utcDate(Instant.parse("2026-12-01T23:59:59Z")))
        assertEquals("2026-12-02", ReportFormatter.utcDate(Instant.parse("2026-12-02T00:00:00Z")))
    }

    @Test
    fun compareVersions() {
        assertTrue(ReportFormatter.compareVersions("6.31.0.012", "6.30.2")!! > 0)
        assertEquals(0, ReportFormatter.compareVersions("6.30.2", "6.30.2.0"))
        assertTrue(ReportFormatter.compareVersions("6.30.1.999", "6.30.2")!! < 0)
        assertTrue(ReportFormatter.compareVersions("6.100", "6.30.2")!! > 0)
        assertTrue(ReportFormatter.compareVersions("6.30.5-beta", "6.30.2")!! > 0)
        assertNull(ReportFormatter.compareVersions("beta", "6.30.2"))
    }

    @Test
    fun meetsMinVersion() {
        assertEquals(true, ReportFormatter.meetsMinVersion("6.30.2.003", SamsungHealthInfo.DATA_SDK_MIN_VERSION))
        assertEquals(false, ReportFormatter.meetsMinVersion("6.29.9", SamsungHealthInfo.DATA_SDK_MIN_VERSION))
        assertNull(ReportFormatter.meetsMinVersion(null, SamsungHealthInfo.DATA_SDK_MIN_VERSION))
    }

    private fun JsonObject.obj(key: String) = this[key]!!.jsonObject
}
