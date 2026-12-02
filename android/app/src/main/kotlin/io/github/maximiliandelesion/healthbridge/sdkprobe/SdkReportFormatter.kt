package io.github.maximiliandelesion.healthbridge.sdkprobe

import io.github.maximiliandelesion.healthbridge.report.ReportFormatter

/** Текст отчёта пробы SDK: человекочитаемая часть на русском + компактный JSON. */
object SdkReportFormatter {

    fun toJson(report: SdkProbeReport): String =
        ReportFormatter.json.encodeToString(SdkProbeReport.serializer(), report)

    fun fromJson(text: String): SdkProbeReport =
        ReportFormatter.json.decodeFromString(SdkProbeReport.serializer(), text)

    fun toClipboardText(report: SdkProbeReport): String = buildString {
        append(toText(report))
        append("\n\nJSON:\n```json\n")
        append(toJson(report))
        append("\n```\n")
    }

    fun toText(report: SdkProbeReport): String = buildString {
        appendLine("HealthBridge — отчёт пробы Samsung Health Data SDK")
        appendLine("Сформирован: ${report.generatedAtUtc} · приложение ${report.appVersion} · формат v${report.reportVersion}")
        appendLine("Значений здоровья в отчёте нет: только типы, счётчики, даты (UTC) и названия полей.")
        report.device?.let { appendLine("Устройство: ${it.manufacturer} ${it.model} · Android ${it.androidRelease} (API ${it.sdkInt})") }
        report.samsungHealth?.let { sh ->
            appendLine(
                if (sh.installed) "Samsung Health: ${sh.versionName ?: "?"} (код ${sh.versionCode ?: "?"})"
                else "Samsung Health: не установлен"
            )
        }
        if (!report.sdkIncluded) {
            appendLine("Data SDK: не включён в эту сборку APK (сборка без библиотеки Samsung).")
            return@buildString
        }
        appendLine("Data SDK: ${report.sdkVersion ?: "?"}")
        val c = report.connection
        if (c == null) {
            appendLine("Подключение: не проверялось")
        } else {
            appendLine("Подключение: ${c.status.titleRu}" + (c.error?.let { " — $it" } ?: ""))
            c.errorMessage?.let { appendLine("  сообщение SDK: $it") }
            if (c.resolvable) appendLine("  у ошибки есть решение (кнопка «Исправить»)")
            if (c.status == SdkConnectionStatus.CONNECTED) {
                appendLine("  разрешения на чтение: выдано ${c.granted.size} из ${c.granted.size + c.missing.size}")
                if (c.missing.isNotEmpty()) appendLine("  без разрешения: ${c.missing.joinToString()}")
            }
        }
        appendLine("Нет в SDK ${report.sdkVersion ?: ""}: ${report.notInSdk.joinToString("; ")}")
        appendLine()

        val scan = report.scan
        if (scan == null) {
            append("Проба типов не запускалась.")
            return@buildString
        }
        val withData = scan.types.count { it.status == SdkTypeStatus.HAS_DATA }
        appendLine("Типы SDK: есть данные — $withData из ${scan.types.size}")
        appendLine("Обозначения: ✓ есть данные, ○ нет записей, ✗ нет разрешения, ! ошибка")
        for (t in scan.types) appendLine("  " + typeLine(t))

        if (scan.sports.isNotEmpty()) {
            appendLine()
            appendLine("Тренировки по видам спорта (сессии; «с X» — сколько сессий содержат X):")
            for (s in scan.sports) appendLine("  " + sportLine(s))
            if (scan.multiSessionExercises > 0) {
                appendLine("  записей с несколькими сессиями: ${scan.multiSessionExercises}")
            }
        }
    }.trimEnd()

    fun typeLine(t: SdkTypeEntry): String = buildString {
        append(t.status.mark).append(' ').append(t.title).append(" (").append(t.id).append(")")
        when (t.status) {
            SdkTypeStatus.HAS_DATA -> {
                append(": ").append(t.records ?: 0)
                if (t.truncated) append("+")
                append(' ').append(t.unit)
                if (t.firstDate != null && t.lastDate != null) append(", ${t.firstDate} … ${t.lastDate}")
                if (t.details.isNotEmpty()) append("; ").append(t.details.entries.joinToString(", ") { "${it.key} ${it.value}" })
                if (t.origins.isNotEmpty()) {
                    append("; источники: ").append(t.origins.entries.joinToString(", ") { "${it.key} ${it.value}" })
                }
            }
            SdkTypeStatus.ERROR -> append(": ").append(t.status.titleRu).append(' ').append(t.error ?: "")
            else -> append(": ").append(t.status.titleRu)
        }
    }.trimEnd()

    fun sportLine(s: SportEntry): String = buildString {
        append(s.sport).append(": ").append(s.sessions)
        if (s.firstDate != null && s.lastDate != null) append(", ${s.firstDate} … ${s.lastDate}")
        val parts = mutableListOf<String>()
        if (s.withSwimmingLog > 0) {
            parts += "SwimmingLog ${s.withSwimmingLog}"
            parts += "с отрезками ${s.withSwimIntervals} (отрезков ${s.swimIntervals}, групп interval ${s.swimIntervalGroups})"
            if (s.strokeTypes.isNotEmpty()) parts += "стили ${s.strokeTypes.joinToString("/")}"
            parts += "с длиной бассейна ${s.withPoolLength}" +
                (if (s.poolLengthUnits.isNotEmpty()) " (${s.poolLengthUnits.joinToString("/")})" else "")
            parts += "с итогами заплыва ${s.withSwimTotals}"
        }
        if (s.withLog > 0) parts += "с журналом ${s.withLog}" + (if (s.logFields.isNotEmpty()) " (${s.logFields.joinToString("/")})" else "")
        if (s.withRoute > 0) parts += "с маршрутом ${s.withRoute}"
        if (s.withHeartRate > 0) parts += "с пульсом ${s.withHeartRate}"
        if (s.withDistance > 0) parts += "с дистанцией ${s.withDistance}"
        if (s.withCount > 0) parts += "со счётом ${s.withCount}" + (if (s.countTypes.isNotEmpty()) " (${s.countTypes.joinToString("/")})" else "")
        if (s.withCadence > 0) parts += "с каденсом ${s.withCadence}"
        if (s.withPower > 0) parts += "с мощностью ${s.withPower}"
        if (s.withVo2Max > 0) parts += "с VO2max ${s.withVo2Max}"
        if (s.autoDetected > 0) parts += "автоопределение ${s.autoDetected}"
        if (parts.isNotEmpty()) append("; ").append(parts.joinToString(", "))
    }
}
