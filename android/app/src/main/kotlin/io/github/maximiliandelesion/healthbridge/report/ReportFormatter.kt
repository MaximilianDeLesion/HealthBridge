package io.github.maximiliandelesion.healthbridge.report

import kotlinx.serialization.json.Json
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Формирует текст отчёта каталога: человекочитаемая часть на русском + компактный JSON. */
object ReportFormatter {

    val json: Json = Json {
        encodeDefaults = true
    }

    private val dateFormatter: DateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE.withZone(ZoneOffset.UTC)

    /** Дата записи в UTC (yyyy-MM-dd) — в отчёт идёт только дата, без времени. */
    fun utcDate(instant: Instant): String = dateFormatter.format(instant)

    fun toJson(report: CatalogReport): String = json.encodeToString(CatalogReport.serializer(), report)

    fun fromJson(text: String): CatalogReport = json.decodeFromString(CatalogReport.serializer(), text)

    /** Полный отчёт для кнопки «Скопировать отчёт каталога». */
    fun toClipboardText(report: CatalogReport): String = buildString {
        append(toText(report))
        append("\n\nJSON:\n```json\n")
        append(toJson(report))
        append("\n```\n")
    }

    fun toText(report: CatalogReport): String = buildString {
        appendLine("HealthBridge — отчёт каталога данных (этап 0)")
        appendLine("Сформирован: ${report.generatedAtUtc} · приложение ${report.appVersion} · формат v${report.reportVersion}")
        appendLine("Значений здоровья в отчёте нет: только типы, число записей и даты (UTC).")
        val d = report.device
        appendLine("Устройство: ${d.manufacturer} ${d.model} · Android ${d.androidRelease} (API ${d.sdkInt})")
        appendLine()

        val hc = report.healthConnect
        appendLine("Health Connect: ${hc.status.titleRu}")
        if (hc.packages.isNotEmpty()) {
            appendLine("  пакеты: " + hc.packages.entries.joinToString(", ") { "${it.key} ${it.value}" })
        }
        if (hc.features.isNotEmpty()) {
            appendLine("  функции: " + hc.features.entries.joinToString(", ") { "${it.key} ${yesNo(it.value)}" })
        }
        appendLine("  чтение в фоне: ${grantText(hc.backgroundReadGranted)}")
        appendLine("  история старше 30 дней: ${grantText(hc.historyReadGranted)}")
        appendLine()

        val sh = report.samsungHealth
        if (sh.installed) {
            val enabled = if (sh.enabled == false) " (отключён)" else ""
            appendLine("Samsung Health: установлен ${sh.versionName ?: "?"} (код ${sh.versionCode ?: "?"})$enabled")
            val meets = when (sh.meetsDataSdkMinVersion) {
                true -> "подходит"
                false -> "слишком старая"
                null -> "не удалось сравнить"
            }
            appendLine("  для Data SDK нужна версия ≥ ${sh.dataSdkMinVersion}: $meets")
        } else {
            appendLine("Samsung Health: не установлен")
        }
        appendLine("  Data SDK: " + if (sh.dataSdkChecked) "проверен" else "не проверялся (нужна библиотека Samsung)")
        appendLine()

        if (!report.scanned) {
            append("Каталог типов не построен.")
            return@buildString
        }

        val withData = report.types.count { it.status == TypeStatus.HAS_DATA }
        appendLine("Типы данных: есть данные — $withData из ${report.types.size}")
        appendLine("Обозначения: ✓ есть данные, ○ нет записей, ✗ нет разрешения, — не поддерживается, ! ошибка; * — ожидался по ТЗ")
        for (category in Category.entries) {
            val inCategory = report.types.filter { it.category == category }
            if (inCategory.isEmpty()) continue
            appendLine("[${category.titleRu}]")
            for (t in inCategory) appendLine("  " + typeLine(t))
        }
    }.trimEnd()

    fun typeLine(t: TypeEntry): String = buildString {
        append(t.status.mark).append(' ').append(t.title)
        if (t.expected) append('*')
        append(" (").append(t.id).append(")")
        when (t.status) {
            TypeStatus.HAS_DATA -> {
                append(": ").append(t.records ?: 0)
                if (t.truncated) append("+")
                append(" зап.")
                if (t.firstDate != null && t.lastDate != null) append(", ${t.firstDate} … ${t.lastDate}")
                if (t.details.isNotEmpty()) {
                    append("; ").append(t.details.entries.joinToString(", ") { "${detailTitle(it.key)} ${it.value}" })
                }
                if (t.origins.isNotEmpty()) {
                    append("; источники: ").append(t.origins.entries.joinToString(", ") { "${it.key} ${it.value}" })
                }
            }
            TypeStatus.ERROR -> append(": ").append(t.status.titleRu).append(" ").append(t.error ?: "")
            else -> append(": ").append(t.status.titleRu)
        }
    }.trimEnd()

    private fun detailTitle(key: String): String = when (key) {
        "withLaps" -> "с кругами"
        "withSegments" -> "с отрезками"
        "withRoute" -> "с маршрутом"
        "withStages" -> "с фазами"
        else -> key
    }

    private fun yesNo(v: Boolean) = if (v) "есть" else "нет"

    private fun grantText(v: Boolean?) = when (v) {
        true -> "разрешение выдано"
        false -> "разрешение не выдано"
        null -> "функция недоступна"
    }

    /**
     * Сравнивает версии вида "6.31.0.012" и "6.30.2" по числовым частям.
     * Возвращает отрицательное, 0 или положительное число; null — версию не удалось разобрать.
     */
    fun compareVersions(a: String, b: String): Int? {
        val pa = numericParts(a) ?: return null
        val pb = numericParts(b) ?: return null
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val x = pa.getOrElse(i) { 0L }
            val y = pb.getOrElse(i) { 0L }
            if (x != y) return x.compareTo(y)
        }
        return 0
    }

    fun meetsMinVersion(versionName: String?, min: String): Boolean? =
        versionName?.let { compareVersions(it, min) }?.let { it >= 0 }

    private fun numericParts(v: String): List<Long>? {
        val core = Regex("^\\s*(\\d+(?:\\.\\d+)*)").find(v)?.groupValues?.get(1) ?: return null
        return core.split('.').map { it.toLongOrNull() ?: return null }
    }
}
