package io.github.maximiliandelesion.healthbridge.diag

import kotlinx.serialization.Serializable

/**
 * Что произошло на шагах 5–10 цепочки в последнем прогоне (ТЗ, раздел 7). Только адреса, версии, коды, счётчики
 * и размеры — без значений здоровья (S-7). Сохраняется в файл приложения и показывается на экране отладки.
 */
@Serializable
data class SyncTrace(
    /** sync — синхронизация, dry_run — пробный прогон, check — «Проверить ПК». */
    val kind: String,
    val atMs: Long,
    var finishedMs: Long? = null,
    /** Кто запустил: кнопка, служба, работа Wi-Fi… */
    var source: String = "",
    var locate: LocateTrace? = null,
    var hello: HelloTrace? = null,
    var read: ReadTrace? = null,
    var build: BuildTrace? = null,
    var send: SendTrace? = null,
    var confirm: ConfirmTrace? = null,
    var status: StatusTrace? = null,
    /** Ошибка, прервавшая прогон целиком (класс исключения или текст). */
    var error: String? = null,
    /** Подключение прогона: server или pc (null — трасса до S10, ПК). Трасса другого подключения на экране не показывается. */
    var mode: String? = null,
)

@Serializable
data class LocateTrace(
    val ok: Boolean,
    val host: String? = null,
    val port: Int? = null,
    /** last — по последнему адресу, mdns — найден заново по mDNS, server — сервер по адресу из QR. */
    val via: String? = null,
    val mdnsSeen: Int = 0,
    val pinMismatch: Boolean = false,
    val reason: String? = null,
    val ms: Long = 0,
    /** Сервер: причина ошибки — dns, tls, timeout, rate_limited, http, network. */
    val kind: String? = null,
    val http: Int = 0,
)

@Serializable
data class HelloTrace(
    val proto: Int,
    val version: String,
    val name: String,
    val paired: Boolean,
    val features: List<String> = emptyList(),
    val mode: String? = null,
)

@Serializable
data class TypeRead(val key: String, val title: String, val records: Int, val points: Int, val error: String? = null, val full: Boolean = false)

@Serializable
data class ReadTrace(val types: List<TypeRead> = emptyList(), val ms: Long = 0, val sdkStatus: String = "", val stoppedBeforeRead: Boolean = false)

@Serializable
data class BuildTrace(
    var batches: Int = 0,
    var records: Int = 0,
    var points: Int = 0,
    var rawBytes: Long = 0,
    var gzBytes: Long = 0,
    /** Очередь после сборки (пакетов, байт на диске). */
    var queueBatches: Int = 0,
    var queueBytes: Long = 0,
    var queueFull: Boolean = false,
)

@Serializable
data class SendTrace(
    var sent: Int = 0,
    var fromQueue: Int = 0,
    var lastHttp: Int = 0,
    var lastCode: String? = null,
    var maxAttempt: Int = 0,
    var attempts: Int = 0,
    var ms: Long = 0,
    var left: Int = 0,
    var dropped: Int = 0,
    var droppedReason: String? = null,
    var stopped: String? = null,
    /** Пробный прогон: пакетов, проверенных ПК через /v1/dry-run, и непроверенных (лимит). */
    var dryChecked: Int = 0,
    var dryUnchecked: Int = 0,
    /** Пробный прогон невозможен: приёмник без dry_run. */
    var dryUnsupported: Boolean = false,
)

@Serializable
data class ErrorItem(val key: String? = null, val code: String? = null, val message: String? = null)

@Serializable
data class ConfirmTrace(
    var accepted: Int = 0,
    var duplicates: Int = 0,
    var rejected: Int = 0,
    var deleted: Int = 0,
    val byType: MutableMap<String, IntArray3> = linkedMapOf(),
    val errors: MutableList<ErrorItem> = ArrayList(),
)

/** accepted / duplicates / rejected (по типу данных). */
@Serializable
data class IntArray3(var accepted: Int = 0, var duplicates: Int = 0, var rejected: Int = 0)

@Serializable
data class StatusTrace(
    val ok: Boolean,
    val error: String? = null,
    val version: String? = null,
    val dbOk: Boolean? = null,
    val dbError: String? = null,
    val dbRecords: Long = 0,
    val totalCounts: Long = 0,
    val types: Int = 0,
    val lastReceiveAt: String? = null,
    val mcpInstalled: Boolean? = null,
    val mcpLastCallAt: String? = null,
    val lastBatchAt: String? = null,
    val problems24h: Int = 0,
    val lastProblem: String? = null,
    /** Сервер: ответ `GET /mcp` без токена (401 — MCP жив и требует вход; 0 — нет ответа); null — не проверялось. */
    val mcpProbe: Int? = null,
)
