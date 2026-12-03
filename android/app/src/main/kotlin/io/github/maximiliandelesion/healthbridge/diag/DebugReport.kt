package io.github.maximiliandelesion.healthbridge.diag

/**
 * Отчёт отладки для буфера обмена (D-3): версии, 10 шагов, плашка, очередь, трассы, журнал.
 * Только статусы, коды, адреса в локальной сети, версии и счётчики — без значений здоровья (S-7);
 * содержимое пакета (D-4) в отчёт не входит.
 */
object DebugReport {
    fun text(
        app: String,
        device: String,
        env: EnvSnapshot,
        steps: List<ChainStep>,
        banner: Banner,
        traces: List<SyncTrace>,
        log: List<String>,
        tokenEncrypted: Boolean,
        sendAttempts: Int,
    ): String = buildString {
        appendLine("HealthBridge — отчёт отладки (без значений здоровья)")
        appendLine("Приложение: $app; устройство: $device")
        appendLine("Сформирован: ${ChainBuilder.fmtMs(env.nowMs)}")
        appendLine()
        appendLine("Итог: ${banner.title}")
        banner.text?.let { appendLine("  $it") }
        appendLine()
        appendLine("Цепочка:")
        for (s in steps) {
            appendLine("${s.n}. ${s.title} — ${s.status.titleRu}" + (s.atMs?.let { " (${ChainBuilder.fmtMs(it)})" } ?: ""))
            if (s.detail.isNotBlank()) s.detail.lines().forEach { appendLine("   $it") }
            s.problem?.let { appendLine("   Проблема: $it") }
            s.hint?.let { appendLine("   Что сделать: $it") }
        }
        appendLine()
        appendLine("Настройки и очередь:")
        appendLine("  подключение: " + (if (env.server) "сервер" else "ПК дома") + (if (env.server) "; через мобильный интернет: " + (if (env.cellularAllowed) "да" else "нет") else ""))
        appendLine("  " + (if (env.server) "сервер" else "ПК") + ": ${env.pcLabel ?: "не сопряжён"}; токен на телефоне: ${if (tokenEncrypted) "зашифрован (Android Keystore)" else "не зашифрован"}")
        appendLine("  Автоматически: ${yes(env.autoEnabled)}; надёжный режим: ${yes(env.reliableEnabled)}; служба работает: ${yes(env.serviceRunning)}")
        appendLine("  Очередь: пакетов ${env.queueBatches}, ${ChainBuilder.kb(env.queueBytes)} из 200 МБ; попыток отправки пакета: $sendAttempts")
        appendLine("  Неудачных попыток подряд: ${env.failCount}" +
            (env.failSinceMs?.let { ", с ${ChainBuilder.fmtMs(it)}" } ?: "") +
            (env.nextRetryMs?.let { ", следующая по расписанию ${ChainBuilder.fmtMs(it)}" } ?: ""))
        for (t in traces.sortedByDescending { it.atMs }) {
            appendLine()
            appendLine("Трасса «${t.kind}» ${ChainBuilder.fmtMs(t.atMs)}" + (if (t.source.isNotBlank()) " (${t.source})" else "") +
                (t.finishedMs?.let { ", ${ChainBuilder.secs(it - t.atMs)}" } ?: ""))
            t.error?.let { appendLine("  ошибка: $it") }
            t.locate?.let { appendLine("  поиск: ok=${it.ok} ${it.host}:${it.port} via=${it.via} mdns=${it.mdnsSeen} pin_mismatch=${it.pinMismatch}" + (it.kind?.let { k -> " kind=$k http=${it.http}" } ?: "") + " ${it.ms} мс") }
            t.hello?.let { appendLine("  hello: proto=${it.proto} version=${it.version} paired=${it.paired} features=${it.features.joinToString(",")}") }
            t.read?.let { r ->
                appendLine("  чтение: ${r.types.size} типов, ${r.ms} мс; SDK: ${r.sdkStatus}")
                r.types.filter { it.records > 0 || it.points > 0 || it.error != null }.forEach {
                    appendLine("    ${it.key}: records=${it.records} points=${it.points}" + (if (it.full) " full" else "") + (it.error?.let { e -> " error=$e" } ?: ""))
                }
            }
            t.build?.let { appendLine("  сборка: batches=${it.batches} records=${it.records} points=${it.points} raw=${it.rawBytes} gz=${it.gzBytes} queue=${it.queueBatches}/${it.queueBytes} full=${it.queueFull}") }
            t.send?.let { appendLine("  отправка: sent=${it.sent} from_queue=${it.fromQueue} http=${it.lastHttp} code=${it.lastCode} attempt=${it.maxAttempt}/${it.attempts} ms=${it.ms} left=${it.left} dropped=${it.dropped} (${it.droppedReason}) dry=${it.dryChecked}/${it.dryUnchecked} dry_unsupported=${it.dryUnsupported}" + (it.stopped?.let { s -> "\n    остановка: $s" } ?: "")) }
            t.confirm?.let { c ->
                appendLine("  подтверждение: accepted=${c.accepted} duplicates=${c.duplicates} rejected=${c.rejected} deleted=${c.deleted}")
                c.byType.forEach { (k, v) -> appendLine("    $k: ${v.accepted}/${v.duplicates}/${v.rejected}") }
                c.errors.forEach { appendLine("    ошибка: ${it.key} ${it.code}: ${it.message}") }
            }
            t.status?.let { appendLine("  статус: ok=${it.ok} ${it.error ?: ""} version=${it.version} db_ok=${it.dbOk} ${it.dbError ?: ""} records=${it.dbRecords} all=${it.totalCounts} types=${it.types} mcp_installed=${it.mcpInstalled} mcp_call=${it.mcpLastCallAt} last_batch=${it.lastBatchAt} problems_24h=${it.problems24h} last_problem=${it.lastProblem}" + (it.mcpProbe?.let { p -> " mcp_probe=$p" } ?: "")) }
        }
        appendLine()
        appendLine("Журнал (последние ${log.size}, новые снизу):")
        log.forEach { appendLine(it) }
    }

    private fun yes(b: Boolean) = if (b) "да" else "нет"
}
