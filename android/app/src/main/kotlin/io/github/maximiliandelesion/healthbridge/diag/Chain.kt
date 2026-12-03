package io.github.maximiliandelesion.healthbridge.diag

import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Статус шага цепочки (ТЗ, раздел 7). WARN — работает, но есть что поправить. */
enum class StepStatus(val titleRu: String, val mark: String) {
    WAITING("ожидает", "○"),
    RUNNING("выполняется", "◔"),
    OK("успех", "✓"),
    WARN("внимание", "!"),
    ERROR("ошибка", "✗"),
    SKIPPED("пропущен", "–"),
}

/** Что можно сделать прямо с экрана, чтобы исправить шаг. */
enum class StepAction(val titleRu: String) {
    WIFI_SETTINGS("Настройки Wi-Fi"),
    SDK_PERMISSIONS("Разрешения Samsung Health"),
    HC_PERMISSIONS("Разрешения Health Connect"),
    INSTALL_HC("Установить Health Connect"),
    LOCAL_NETWORK("Разрешить доступ к сети"),
    NOTIFICATIONS("Разрешить уведомления"),
    BATTERY("Разрешить работу в фоне"),
    PAIR("Сопрячь заново"),
    CHECK_PC("Проверить ПК"),
    DRY_RUN("Пробный прогон"),
    SYNC("Синхронизировать"),
}

data class ChainStep(
    val n: Int,
    val title: String,
    val status: StepStatus,
    val atMs: Long? = null,
    /** Что показываем: адрес, версии, счётчики. */
    val detail: String = "",
    /** Понятная причина ошибки или замечания. */
    val problem: String? = null,
    /** Что сделать. */
    val hint: String? = null,
    val action: StepAction? = null,
)

/** Состояние телефона для шагов 1–3 и очереди (собирает EnvProbe). Без значений здоровья. */
data class EnvSnapshot(
    val nowMs: Long,
    val wifi: Boolean,
    val cellular: Boolean = false,
    val noNetwork: Boolean = false,
    val unmetered: Boolean = true,
    val vpn: Boolean = false,
    val phoneIp: String? = null,
    val shealthVersion: String? = null,
    val sdkIncluded: Boolean = true,
    /** null — не проверяли; иначе — сколько типов SDK с разрешением. */
    val sdkGranted: Int? = null,
    val sdkTotal: Int = 15,
    val sdkError: String? = null,
    /** available / not_installed / update_required. */
    val hcStatus: String = "available",
    val hcGranted: Int = 0,
    val hcTotal: Int = 0,
    val notificationsOk: Boolean = true,
    val localNetworkOk: Boolean = true,
    val batteryOk: Boolean = true,
    val paired: Boolean = true,
    val tokenBroken: Boolean = false,
    val pcLabel: String? = null,
    val autoEnabled: Boolean = true,
    val reliableEnabled: Boolean = true,
    val serviceRunning: Boolean = true,
    val queueBatches: Int = 0,
    val queueBytes: Long = 0,
    val failCount: Int = 0,
    val failSinceMs: Long? = null,
    val nextRetryMs: Long? = null,
)

/** Плашка D-1: одна строка состояния и, если есть, что сделать. */
data class Banner(val status: StepStatus, val title: String, val text: String? = null, val step: Int? = null)

/**
 * Цепочка из 10 шагов (ТЗ, раздел 7) по состоянию телефона [EnvSnapshot] и последней трассе прогона [SyncTrace].
 * Чистая функция: тексты ошибок и подсказки — здесь, одни для экрана, журнала и отчёта.
 */
object ChainBuilder {
    const val RESTART_PC = "Перезапустите приёмник на ПК: powershell -ExecutionPolicy Bypass -File pc\\tools\\hb.ps1 " +
        "install-autostart (сам перезапустит иконку в трее с обновлённым кодом)."
    val TITLES = listOf(
        "Wi-Fi", "Разрешения", "Источники данных", "Чтение", "Поиск ПК",
        "Связь и сопряжение", "Сборка пакета", "Отправка", "Подтверждение ПК", "MCP на ПК",
    )
    const val MAX_QUEUE_BYTES = 200L * 1024 * 1024
    const val WARN_QUEUE_BYTES = MAX_QUEUE_BYTES / 5 * 4

    /** [busyStep] — идёт прогон: этот шаг «выполняется», следующие «ожидают». */
    fun build(env: EnvSnapshot, trace: SyncTrace?, busyStep: Int? = null): List<ChainStep> =
        applyBusy(listOf(wifi(env), permissions(env), sources(env)) + traceSteps(trace, env), busyStep)

    fun applyBusy(steps: List<ChainStep>, busyStep: Int?): List<ChainStep> {
        if (busyStep == null) return steps
        return steps.map {
            when {
                it.n == busyStep -> it.copy(status = StepStatus.RUNNING, problem = null, hint = null, action = null)
                it.n > busyStep && it.n >= 4 -> it.copy(status = StepStatus.WAITING, problem = null, hint = null, action = null)
                else -> it
            }
        }
    }

    fun banner(steps: List<ChainStep>, env: EnvSnapshot, trace: SyncTrace?): Banner {
        val err = steps.firstOrNull { it.status == StepStatus.ERROR }
        if (err != null) return Banner(StepStatus.ERROR, "Шаг ${err.n}. ${err.title}: ${err.problem ?: "ошибка"}", err.hint, err.n)
        if (steps.any { it.status == StepStatus.RUNNING }) return Banner(StepStatus.RUNNING, "Идёт проверка цепочки…")
        if (trace == null) return Banner(StepStatus.WAITING, "Цепочка ещё не проверялась", "Нажмите «Проверить ПК» или «Пробный прогон».")
        val warn = steps.firstOrNull { it.status == StepStatus.WARN }
        val queue = if (env.queueBatches > 0) " В очереди на телефоне пакетов: ${env.queueBatches}." else ""
        if (warn != null) return Banner(StepStatus.WARN, "Работает, но есть замечание — шаг ${warn.n}. ${warn.title}: ${warn.problem ?: ""}",
            (warn.hint ?: "") + queue, warn.n)
        val last = when (trace.kind) {
            "sync" -> "последняя синхронизация ${fmtMs(trace.finishedMs ?: trace.atMs)}"
            "dry_run" -> "пробный прогон ${fmtMs(trace.finishedMs ?: trace.atMs)}"
            else -> "проверка ПК ${fmtMs(trace.finishedMs ?: trace.atMs)}"
        }
        return Banner(StepStatus.OK, "Все шаги успешны: $last", queue.trim().ifEmpty { null })
    }

    // --- шаги 1–3: телефон ---------------------------------------------------------------------------

    private fun wifi(env: EnvSnapshot): ChainStep {
        val ip = env.phoneIp?.let { ", адрес телефона $it" } ?: ""
        val t = TITLES[0]
        return when {
            env.noNetwork -> ChainStep(1, t, StepStatus.ERROR, env.nowMs, "сети нет",
                "Телефон не подключён ни к какой сети.", "Подключитесь к домашней сети Wi-Fi.", StepAction.WIFI_SETTINGS)
            !env.wifi -> ChainStep(1, t, StepStatus.ERROR, env.nowMs, if (env.cellular) "мобильная сеть$ip" else "не Wi-Fi$ip",
                "Телефон в мобильной сети, а не в Wi-Fi.",
                "Подключитесь к домашней сети Wi-Fi: данные идут на ПК только по ней.", StepAction.WIFI_SETTINGS)
            !env.unmetered -> ChainStep(1, t, StepStatus.WARN, env.nowMs, "Wi-Fi$ip",
                "Эта сеть Wi-Fi помечена как «с тарификацией» — фоновая синхронизация её пропускает.",
                "Настройки → Подключения → Wi-Fi → ⚙ у сети → Тарификация: «Без тарификации».", StepAction.WIFI_SETTINGS)
            else -> ChainStep(1, t, StepStatus.OK, env.nowMs, "Wi-Fi без тарификации$ip" + if (env.vpn) ", включён VPN" else "",
                hint = if (env.vpn) "VPN может мешать связи с ПК в домашней сети — если шаг 5 не проходит, выключите его." else null)
        }
    }

    private fun permissions(env: EnvSnapshot): ChainStep {
        val t = TITLES[1]
        val detail = buildList {
            if (env.sdkIncluded) add("Samsung Health: " + (env.sdkGranted?.let { "$it из ${env.sdkTotal} типов" } ?: "не проверено"))
            if (env.hcStatus == "available") add("Health Connect: ${env.hcGranted} из ${env.hcTotal}")
            add("локальная сеть: " + yes(env.localNetworkOk))
            add("уведомления: " + yes(env.notificationsOk))
            add("батарея: " + if (env.batteryOk) "без ограничений" else "оптимизируется")
        }.joinToString("; ")
        fun s(st: StepStatus, problem: String, hint: String, a: StepAction) = ChainStep(2, t, st, env.nowMs, detail, problem, hint, a)
        return when {
            !env.localNetworkOk -> s(StepStatus.ERROR, "Нет доступа к локальной сети — телефон не увидит ПК.",
                "Нажмите кнопку и разрешите «Устройства поблизости / локальная сеть».", StepAction.LOCAL_NETWORK)
            env.sdkIncluded && env.sdkError == null && env.sdkGranted == 0 -> s(StepStatus.ERROR,
                "Samsung Health не дал разрешений на чтение ни одного типа.",
                "Нажмите кнопку и отметьте все типы в окне Samsung Health.", StepAction.SDK_PERMISSIONS)
            !env.sdkIncluded && env.hcStatus == "available" && env.hcGranted == 0 -> s(StepStatus.ERROR,
                "Health Connect не дал разрешений на чтение.", "Нажмите кнопку и разрешите чтение всех типов.", StepAction.HC_PERMISSIONS)
            !env.batteryOk && env.autoEnabled -> s(StepStatus.WARN,
                "Samsung может усыплять HealthBridge в фоне — тогда данные не уйдут, пока приложение закрыто.",
                "Нажмите кнопку, затем в настройках приложения: Батарея → «Без ограничений».", StepAction.BATTERY)
            !env.notificationsOk && env.autoEnabled && env.reliableEnabled -> s(StepStatus.WARN,
                "Уведомления выключены — не видно, работает ли служба «HealthBridge: связь с ПК».",
                "Разрешите уведомления (служба работает и без них).", StepAction.NOTIFICATIONS)
            env.sdkIncluded && env.sdkGranted != null && env.sdkGranted < env.sdkTotal -> s(StepStatus.WARN,
                "Samsung Health разрешил не все типы: ${env.sdkGranted} из ${env.sdkTotal}.",
                "Если нужны все данные — нажмите кнопку и отметьте остальные типы.", StepAction.SDK_PERMISSIONS)
            else -> ChainStep(2, t, StepStatus.OK, env.nowMs, detail)
        }
    }

    private fun sources(env: EnvSnapshot): ChainStep {
        val t = TITLES[2]
        val sh = env.shealthVersion?.let { "Samsung Health $it" } ?: "Samsung Health не установлен"
        val sdk = when {
            !env.sdkIncluded -> "SDK не включён в эту сборку"
            env.sdkError != null -> "SDK не подключается (${env.sdkError})"
            else -> "SDK подключён"
        }
        val hc = when (env.hcStatus) {
            "available" -> "Health Connect доступен"
            "update_required" -> "Health Connect нужно обновить"
            else -> "Health Connect не установлен"
        }
        val detail = "$sh; $sdk; $hc"
        return when {
            env.sdkIncluded && env.shealthVersion == null -> ChainStep(3, t, StepStatus.ERROR, env.nowMs, detail,
                "Samsung Health не установлен.", "Установите Samsung Health из Galaxy Store и войдите в аккаунт Samsung.")
            env.sdkIncluded && env.sdkError != null -> ChainStep(3, t, StepStatus.ERROR, env.nowMs, detail,
                "Samsung Health Data SDK не подключается (${env.sdkError}).",
                "Откройте Samsung Health и включите в нём режим разработчика (docs/SDK_SETUP.md), затем — карточку «Samsung Health Data SDK» ниже: «Подключить».")
            !env.sdkIncluded && env.hcStatus != "available" -> ChainStep(3, t, StepStatus.ERROR, env.nowMs, detail,
                "Нет ни SDK, ни Health Connect — читать данные неоткуда.", "Установите или обновите Health Connect.", StepAction.INSTALL_HC)
            !env.sdkIncluded -> ChainStep(3, t, StepStatus.WARN, env.nowMs, detail,
                "Сборка без Samsung Health Data SDK: уйдёт только то, что есть в Health Connect.",
                "Поставьте APK, собранный с SDK (android\\tools\\build-with-sdk.ps1).")
            env.hcStatus == "update_required" -> ChainStep(3, t, StepStatus.WARN, env.nowMs, detail,
                "Health Connect нужно обновить (данные других приложений).", "Обновите Health Connect в Google Play.", StepAction.INSTALL_HC)
            else -> ChainStep(3, t, StepStatus.OK, env.nowMs, detail)
        }
    }

    // --- шаги 4–10: по трассе прогона -----------------------------------------------------------------

    fun traceSteps(trace: SyncTrace?, env: EnvSnapshot): List<ChainStep> {
        val at = trace?.let { it.finishedMs ?: it.atMs }
        val waitHint = "Нажмите «Проверить ПК», «Пробный прогон» или «Синхронизировать сейчас»."
        fun waiting(n: Int, detail: String = "ещё не выполнялся") =
            ChainStep(n, TITLES[n - 1], StepStatus.WAITING, null, detail, hint = waitHint)
        fun st(n: Int, s: StepStatus, detail: String, problem: String? = null, hint: String? = null, a: StepAction? = null) =
            ChainStep(n, TITLES[n - 1], s, at, detail, problem, hint, a)

        val out = ArrayList<ChainStep>()
        // 4. Чтение
        val read = trace?.read
        out += when {
            trace == null -> waiting(4)
            trace.kind == "check" -> st(4, StepStatus.SKIPPED, "«Проверить ПК» данные не читает")
            read == null -> st(4, StepStatus.SKIPPED, "не читалось" + (trace.error?.let { ": $it" } ?: ""))
            read.stoppedBeforeRead -> st(4, StepStatus.SKIPPED,
                "новые данные не читались: ПК недоступен — они ждут в Samsung Health и прочитаются после включения ПК")
            else -> {
                val bad = read.types.filter { it.error != null }
                val recs = read.types.sumOf { it.records }
                val pts = read.types.sumOf { it.points }
                val detail = "прочитано записей $recs, точек $pts по ${read.types.size} типам за ${secs(read.ms)}" +
                    (if (read.types.any { it.full }) "; полная загрузка части типов" else "")
                when {
                    bad.isNotEmpty() -> st(4, StepStatus.ERROR, detail,
                        "Не прочитано: " + bad.take(3).joinToString("; ") { "${it.title} — ${it.error}" } + if (bad.size > 3) "; ещё ${bad.size - 3}" else "",
                        "Эти типы прочитаются при следующей синхронизации. Если ошибка повторяется — «Скопировать отчёт отладки».")
                    read.types.isEmpty() -> st(4, StepStatus.WARN, "ни одного типа",
                        "Нет типов для чтения: нет разрешений или источников.", "Проверьте шаги 2 и 3.")
                    recs == 0 && pts == 0 && read.types.all { it.full } -> st(4, StepStatus.WARN, detail,
                        "Пустой результат полной загрузки.",
                        "Проверьте, что в Samsung Health есть данные за выбранную глубину загрузки и выданы разрешения.")
                    else -> st(4, StepStatus.OK, if (recs == 0 && pts == 0) "новых данных нет (${read.types.size} типов, ${secs(read.ms)})" else detail)
                }
            }
        }
        // 5. Поиск ПК
        val loc = trace?.locate
        out += when {
            env.tokenBroken -> st(5, StepStatus.ERROR, "—", "Сохранённый токен ПК не расшифровывается (ключ телефона сброшен).",
                "Сопрягите телефон заново по QR-коду.", StepAction.PAIR)
            !env.paired -> ChainStep(5, TITLES[4], StepStatus.ERROR, env.nowMs, "ПК не сопряжён", "Телефон ещё не сопряжён с ПК.",
                "На ПК: меню иконки HealthBridge в трее → «Сопрячь телефон…», на телефоне — «Сканировать QR-код ПК».", StepAction.PAIR)
            trace == null || loc == null -> waiting(5)
            loc.ok -> st(5, StepStatus.OK, "ПК ${loc.host}:${loc.port} — " +
                (if (loc.via == "mdns") "адрес найден заново по mDNS" else "по последнему известному адресу") + ", ${secs(loc.ms)}")
            loc.pinMismatch -> st(5, StepStatus.WARN, "по адресу ${loc.host}:${loc.port} ответил сервер с чужим сертификатом",
                "Найден сервер, но с другим сертификатом (см. шаг 6).")
            loc.mdnsSeen > 0 -> st(5, StepStatus.ERROR, "последний адрес ${loc.host}:${loc.port}; mDNS нашёл служб: ${loc.mdnsSeen}",
                "ПК найден по mDNS, но не отвечает.",
                "Проверьте брандмауэр Windows: разрешите pythonw.exe в частной сети (TCP 8765). Если только что включили ПК — подождите минуту.",
                StepAction.CHECK_PC)
            else -> st(5, StepStatus.ERROR, "последний адрес ${loc.host}:${loc.port}; mDNS ничего не нашёл",
                "ПК не найден: он выключен, приёмник не запущен или телефон в другой сети." + failText(env),
                "Включите ПК и проверьте иконку HealthBridge в трее (зелёная или жёлтая). Телефон и ПК должны быть в одной сети. " +
                    "Данные не теряются: они ждут на телефоне и уйдут после включения ПК.", StepAction.CHECK_PC)
        }
        // 6. Связь и сопряжение
        val h = trace?.hello
        out += when {
            !env.paired || env.tokenBroken -> st(6, StepStatus.SKIPPED, "нет сопряжения")
            trace == null || loc == null -> waiting(6)
            loc.pinMismatch -> st(6, StepStatus.ERROR, "отпечаток сертификата не совпал",
                "Отпечаток сертификата ПК не совпал с запомненным при сопряжении.",
                "Если вы переустанавливали приёмник или сменили ПК — сопрягите заново по QR-коду. Если нет — это чужое устройство в сети.",
                StepAction.PAIR)
            !loc.ok || h == null -> st(6, StepStatus.SKIPPED, "ПК не найден (шаг 5)")
            h.proto != 1 -> st(6, StepStatus.ERROR, "протокол ${h.proto}", "Приёмник другой версии протокола.",
                "Обновите HealthBridge на телефоне и ПК до одной версии.")
            !h.paired -> st(6, StepStatus.ERROR, "приёмник ${h.version}, ${h.name}: телефон не узнан",
                "ПК не узнаёт телефон: устройство отозвано (healthbridge revoke) или база на ПК создана заново.",
                "Сопрягите заново: «Забыть ПК», затем QR-код из меню иконки в трее.", StepAction.PAIR)
            else -> {
                val missing = listOf("deleted", "present", "dry_run").filter { it !in h.features }
                val detail = "${h.name}: приёмник ${h.version}, протокол ${h.proto}, отпечаток совпал, телефон узнан"
                if (missing.isNotEmpty()) st(6, StepStatus.WARN, detail,
                    "Приёмник устарел (нет: ${missing.joinToString()}) — удаления или пробный прогон не работают.", RESTART_PC)
                else st(6, StepStatus.OK, detail)
            }
        }
        // 7. Сборка пакета
        val b = trace?.build
        val queue = if (env.queueBatches > 0) "; в очереди на телефоне пакетов ${env.queueBatches} (${kb(env.queueBytes)})" else ""
        out += when {
            env.queueBytes > MAX_QUEUE_BYTES || b?.queueFull == true -> st(7, StepStatus.ERROR, "очередь ${kb(env.queueBytes)}",
                "Очередь на телефоне переполнена (больше 200 МБ) — новые данные не читаются.",
                "Данные не потеряны: они остаются в Samsung Health. Включите ПК и нажмите «Синхронизировать сейчас» — очередь уйдёт, и чтение продолжится.",
                StepAction.SYNC)
            env.queueBytes >= WARN_QUEUE_BYTES -> st(7, StepStatus.WARN, "очередь ${kb(env.queueBytes)} из 200 МБ",
                "Очередь на телефоне почти заполнена.", "Включите ПК, чтобы очередь ушла; при 200 МБ новые данные перестанут читаться.", StepAction.SYNC)
            trace == null -> waiting(7)
            trace.kind == "check" -> st(7, StepStatus.SKIPPED, "«Проверить ПК» пакеты не собирает$queue")
            b == null || trace.read?.stoppedBeforeRead == true -> st(7, StepStatus.SKIPPED, "пакеты не собирались$queue")
            b.batches == 0 -> st(7, StepStatus.OK, "новых пакетов нет$queue")
            else -> st(7, StepStatus.OK, "пакетов ${b.batches}: записей ${b.records}, точек ${b.points}; " +
                "${kb(b.rawBytes)} → ${kb(b.gzBytes)} после сжатия" + (if (trace.kind == "dry_run") " (в очередь не положены)" else "") + queue)
        }
        // 8. Отправка
        val s = trace?.send
        val stopped = s?.stopped ?: trace?.error
        out += when {
            trace == null -> waiting(8)
            trace.kind == "check" -> st(8, StepStatus.SKIPPED, "«Проверить ПК» пакеты не отправляет")
            trace.kind == "dry_run" -> when {
                loc?.ok != true -> st(8, StepStatus.SKIPPED, "ПК не найден — пакеты проверены только на телефоне")
                s == null -> st(8, StepStatus.SKIPPED, "нечего проверять")
                s.dryUnsupported -> st(8, StepStatus.WARN, "пробный прогон на ПК недоступен",
                    "Приёмник на ПК старый и не умеет пробный прогон — пакеты проверены только на телефоне.", RESTART_PC)
                s.dryChecked == 0 && s.dryUnchecked > 0 -> st(8, StepStatus.ERROR, "ПК не принял пробные пакеты: ${httpText(s.lastHttp, s.lastCode)}",
                    "ПК не ответил на пробный пакет.", httpHint(s.lastHttp, s.lastCode))
                s.dryChecked == 0 -> st(8, StepStatus.OK, "отправлять нечего")
                else -> st(8, StepStatus.OK, "ПК проверил пакетов ${s.dryChecked} и ничего не сохранил (пробный прогон), ${secs(s.ms)}" +
                    if (s.dryUnchecked > 0) "; не проверено ${s.dryUnchecked} (лимит 20 пакетов)" else "")
            }
            stopped?.startsWith("ПК не узнаёт") == true -> st(8, StepStatus.ERROR, httpText(401, "unauthorized"),
                "ПК не узнаёт телефон (401) — устройство отозвано.", "Сопрягите заново; пакеты ждут в очереди.", StepAction.PAIR)
            loc?.ok != true -> st(8, StepStatus.SKIPPED, "не отправлялось: ПК не найден" + failText(env) + queue)
            s == null -> st(8, StepStatus.SKIPPED, "не отправлялось")
            s.dropped > 0 -> st(8, StepStatus.ERROR, "отправлено ${s.sent}; ПК отклонил пакетов ${s.dropped} (${s.droppedReason})",
                "ПК отклонил пакетов: ${s.dropped} (${s.droppedReason}).",
                if (s.droppedReason?.startsWith("413") == true) "Пакет больше лимита приёмника: увеличьте max_body_bytes в настройках ПК или сообщите об ошибке (отчёт отладки)."
                else "Скопируйте отчёт отладки: в нём коды ошибок. Отклонённые пакеты удалены из очереди, повтор не поможет.")
            stopped != null -> st(8, StepStatus.ERROR, "отправлено ${s.sent}; ${httpText(s.lastHttp, s.lastCode)}; попытка ${s.maxAttempt} из ${s.attempts}" + queue,
                stopped + failText(env), "Данные остаются в очереди и уйдут при следующей попытке.", StepAction.SYNC)
            s.sent == 0 -> st(8, StepStatus.OK, "отправлять нечего$queue")
            else -> st(8, StepStatus.OK, "отправлено пакетов ${s.sent}" + (if (s.fromQueue > 0) " (из очереди ${s.fromQueue})" else "") +
                ", ответ ${s.lastHttp}, попыток на пакет до ${s.maxAttempt} из ${s.attempts}, ${secs(s.ms)}$queue")
        }
        // 9. Подтверждение ПК
        val c = trace?.confirm
        val dry = trace?.kind == "dry_run"
        val sentAny = (s?.sent ?: 0) > 0 || (s?.dryChecked ?: 0) > 0
        out += when {
            trace == null -> waiting(9)
            c == null || !sentAny -> st(9, StepStatus.SKIPPED, if (trace.kind == "check") "«Проверить ПК» пакеты не отправляет" else "подтверждать нечего")
            else -> {
                val types = c.byType.entries.take(8).joinToString("; ") { (t, n) -> "$t ${n.accepted}/${n.duplicates}/${n.rejected}" }
                val detail = (if (dry) "было бы: " else "") + "принято ${c.accepted}, повторов ${c.duplicates}, отклонено ${c.rejected}" +
                    (if (c.deleted > 0) ", скрыто удалённых ${c.deleted}" else "") +
                    (if (types.isNotEmpty()) "\nпо типам (принято/повторов/отклонено): $types" else "") +
                    if (dry) "\nпробный прогон: на ПК ничего не сохранено" else ""
                if (c.rejected > 0 || c.errors.any { it.code == "reconcile_refused" }) {
                    val first = c.errors.firstOrNull()?.let { " Первая: ${it.key ?: "?"} — ${it.code}: ${it.message}" } ?: ""
                    st(9, StepStatus.WARN, detail, "ПК отклонил записей: ${c.rejected} (422, ошибка схемы).$first",
                        "Остальные записи приняты. Список ошибок — в отчёте отладки; пришлите его разработчику.")
                } else st(9, StepStatus.OK, detail)
            }
        }
        // 10. MCP на ПК
        val ps = trace?.status
        out += when {
            trace == null -> waiting(10)
            ps == null -> st(10, StepStatus.SKIPPED, "статус ПК не запрашивался (ПК недоступен)")
            !ps.ok -> st(10, StepStatus.ERROR, "нет ответа", "ПК не отдал статус: ${ps.error}.", "Проверьте приёмник на ПК. $RESTART_PC", StepAction.CHECK_PC)
            ps.version == null -> st(10, StepStatus.WARN, "записей в хранилище ${ps.dbRecords}",
                "Приёмник на ПК старее 0.4.0 и не сообщает про базу и MCP.", RESTART_PC)
            ps.dbOk == false -> st(10, StepStatus.ERROR, "приёмник ${ps.version}",
                "База данных на ПК не открывается (${ps.dbError}).", "Перезапустите приёмник; если не помогло — «Открыть журнал» в меню иконки на ПК. $RESTART_PC")
            ps.mcpInstalled == false -> st(10, StepStatus.ERROR, mcpDetail(ps),
                "MCP-сервер HealthBridge не прописан в Claude Desktop.",
                "На ПК: powershell -ExecutionPolicy Bypass -File pc\\tools\\hb.ps1 install-claude, затем полностью закройте и откройте Claude Desktop.")
            ps.mcpInstalled == null -> st(10, StepStatus.WARN, mcpDetail(ps), "Конфиг Claude Desktop на ПК не найден.",
                "Установите Claude Desktop и выполните на ПК hb.ps1 install-claude.")
            ps.mcpLastCallAt == null -> st(10, StepStatus.WARN, mcpDetail(ps), "Claude ещё ни разу не обращался к данным.",
                "Перезапустите Claude Desktop после install-claude и спросите его, например: «Какие данные есть в HealthBridge?»")
            ps.problems24h > 0 -> st(10, StepStatus.WARN, mcpDetail(ps), "В журнале приёмника за сутки замечаний: ${ps.problems24h}. Последнее: ${ps.lastProblem}.",
                "Обычно это 401 от отозванного устройства или отклонённые записи; подробности — «Открыть журнал» на ПК.")
            else -> st(10, StepStatus.OK, mcpDetail(ps))
        }
        return out
    }

    /** Строки журнала по итогам прогона: замечания и ошибки шагов 4–10 и одна строка итога. */
    fun logLines(trace: SyncTrace, env: EnvSnapshot): List<Triple<Char, Int, String>> {
        val steps = traceSteps(trace, env)
        val out = ArrayList<Triple<Char, Int, String>>()
        for (s in steps) {
            when (s.status) {
                StepStatus.ERROR -> out += Triple('E', s.n, "${s.title}: ${s.problem ?: s.detail}")
                StepStatus.WARN -> out += Triple('W', s.n, "${s.title}: ${s.problem ?: s.detail}")
                else -> {}
            }
        }
        if (out.none { it.first == 'E' }) {
            val last = steps.lastOrNull { it.status == StepStatus.OK && it.n >= 7 }
            if (last != null) out += Triple('I', last.n, "${last.title}: ${last.detail.lineSequence().first()}")
        }
        return out
    }

    private fun mcpDetail(ps: StatusTrace): String = "приёмник ${ps.version ?: "?"}; в хранилище записей ${ps.dbRecords}, всего с точками рядов ${ps.totalCounts} (${ps.types} типов); " +
        "последний пакет ${iso(ps.lastReceiveAt)}; вызов MCP ${iso(ps.mcpLastCallAt)}"

    private fun failText(env: EnvSnapshot): String {
        if (env.failCount <= 0) return ""
        val since = env.failSinceMs?.let { " с ${fmtMs(it)}" } ?: ""
        val next = env.nextRetryMs?.let { "; следующая попытка по расписанию ${fmtMs(it)} (или сразу — кнопкой и при подключении к Wi-Fi)" } ?: ""
        return " Недоступен$since, неудачных попыток подряд: ${env.failCount}$next."
    }

    private fun httpText(status: Int, code: String?): String = when {
        status == 0 -> "нет ответа" + (code?.let { " ($it)" } ?: "")
        else -> "ответ $status" + (code?.let { " $it" } ?: "")
    }

    private fun httpHint(status: Int, code: String?): String = when {
        status == 0 -> "Нет связи с ПК — проверьте шаг 5."
        status == 401 -> "Сопрягите заново."
        status == 404 -> RESTART_PC
        status == 413 -> "Пакет больше лимита приёмника."
        status >= 500 -> "Внутренняя ошибка приёмника: «Открыть журнал» в меню иконки на ПК."
        else -> "Скопируйте отчёт отладки (код $status ${code ?: ""})."
    }

    private fun yes(b: Boolean) = if (b) "да" else "нет"

    fun secs(ms: Long): String = if (ms < 1000) "$ms мс" else "%.1f с".format(ms / 1000.0)

    fun kb(bytes: Long): String = when {
        bytes >= 1024L * 1024 -> "%.1f МБ".format(bytes / 1024.0 / 1024.0)
        else -> "${(bytes + 1023) / 1024} КБ"
    }

    private val FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("dd.MM HH:mm")

    fun fmtMs(ms: Long): String = FMT.format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))

    private fun iso(s: String?): String = s?.let { runCatching { fmtMs(OffsetDateTime.parse(it).toInstant().toEpochMilli()) }.getOrDefault(it) } ?: "не было"
}
