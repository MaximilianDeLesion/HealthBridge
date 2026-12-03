package io.github.maximiliandelesion.healthbridge.work

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import io.github.maximiliandelesion.healthbridge.R
import io.github.maximiliandelesion.healthbridge.sync.ConnMode
import io.github.maximiliandelesion.healthbridge.sync.RetryPolicy
import io.github.maximiliandelesion.healthbridge.sync.SyncReport
import io.github.maximiliandelesion.healthbridge.sync.SyncRunner
import io.github.maximiliandelesion.healthbridge.sync.SyncStore
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Фоновая синхронизация (ТЗ A-10, A-11, A-17): ищет ПК, отправляет очередь, читает новое.
 * ПК недоступен — повтор с нарастающей паузой (WorkManager), не больше [MAX_RETRIES] раз; дальше — по расписанию.
 */
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val store = SyncStore(applicationContext)
        val log = BgLog.of(applicationContext)
        val server = store.mode == ConnMode.SERVER
        val via = when {
            SyncScheduler.TAG_WIFI in tags -> if (server) "работа «сеть»" else "работа Wi-Fi"
            SyncScheduler.TAG_PERIODIC in tags -> "по расписанию"
            SyncScheduler.TAG_FOLLOWUP in tags -> if (server) "повтор после появления сети" else "повтор после Wi-Fi"
            else -> "фон"
        }
        if (store.endpoint == null || !store.autoEnabled) {
            log.add(via, "пропуск: автосинхронизация выключена или " + if (server) "сервер не сопряжён" else "ПК не сопряжён")
            return Result.success()
        }
        SyncService.ensure(applicationContext, via) // надёжный режим: служба могла быть остановлена системой
        // A-16: ПК недоступен несколько раз подряд — проверки по расписанию реже (до раза в час). Wi-Fi и кнопки — сразу.
        val scheduled = SyncScheduler.TAG_PERIODIC in tags || SyncScheduler.TAG_FOLLOWUP in tags
        if (scheduled && !RetryPolicy.due(store.failCount, store.lastFailAt, Instant.now())) {
            val next = RetryPolicy.nextAt(store.failCount, store.lastFailAt)?.let { FMT.format(it.atZone(ZoneId.systemDefault())) }
            log.add(via, "пропуск: " + (if (server) "сервер" else "ПК") + " недоступен ${store.failCount} раз подряд, следующая попытка не раньше $next", step = 8)
            return Result.success()
        }
        log.add(via, "запущена, попытка ${runAttemptCount + 1}; ${BgLog.network(applicationContext)}")
        val report = try {
            SyncRunner.run(applicationContext, dryRun = false, background = true, source = via)
        } catch (e: kotlinx.coroutines.CancellationException) {
            val reason = if (Build.VERSION.SDK_INT >= 31) " (причина ${stopReason})" else ""
            log.add(via, "остановлена системой$reason", BgLog.Level.W)
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "background sync failed: ${e.javaClass.simpleName}")
            store.autoStatus = "${now()} — ошибка ${e.javaClass.simpleName}"
            log.add(via, "ошибка ${e.javaClass.simpleName}", BgLog.Level.E)
            return retryOrGiveUp()
        }
        if (report == null) { // идёт синхронизация с экрана или из службы
            log.add(via, "пропуск: уже идёт другая синхронизация")
            return Result.success()
        }
        store.autoStatus = "${now()} ($via) — ${shortText(report)}"
        val wifiRetry = report.retryLater && SyncScheduler.TAG_WIFI in tags && runAttemptCount + 1 < MAX_RETRIES
        log.add(via, shortText(report) + if (wifiRetry) " Повтор позже." else "", levelOf(report))
        Log.i(TAG, "background sync ok=${report.ok} pending=${report.pending} retry=${report.retryLater}")
        // Периодическая придёт сама (с нарастающей паузой) — повторять её через WorkManager не нужно.
        if (report.retryLater) return if (SyncScheduler.TAG_WIFI in tags) retryOrGiveUp() else Result.success()
        if (SyncScheduler.TAG_WIFI in tags) SyncScheduler.followUp(applicationContext)
        return Result.success()
    }

    private fun retryOrGiveUp(): Result = if (runAttemptCount < MAX_RETRIES) Result.retry() else Result.success()

    /** Для ускоренной работы на Android 11 и ниже WorkManager запускает её как службу переднего плана. */
    override suspend fun getForegroundInfo(): ForegroundInfo {
        val nm = applicationContext.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Синхронизация с ПК", NotificationManager.IMPORTANCE_MIN))
        }
        val n = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(if (SyncStore(applicationContext).mode == ConnMode.SERVER) "HealthBridge: отправка на сервер" else "HealthBridge: отправка на ПК")
            .setOngoing(true)
            .setSilent(true)
            .build()
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(NOTIFICATION_ID, n)
    }

    companion object {
        private const val TAG = "HealthBridgeWork"
        private const val CHANNEL = "sync"
        private const val NOTIFICATION_ID = 17
        const val MAX_RETRIES = 6
        private val FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("dd.MM HH:mm")

        fun now(): String = FMT.format(Instant.now().atZone(ZoneId.systemDefault()))

        fun levelOf(r: SyncReport): BgLog.Level = when {
            r.error != null -> BgLog.Level.E
            r.retryLater -> BgLog.Level.W
            r.stopped != null || !r.ok -> BgLog.Level.E
            else -> BgLog.Level.I
        }

        /** Одна строка для экрана: без значений здоровья, только итог. */
        fun shortText(r: SyncReport): String = when {
            r.error != null -> r.error
            r.stopped != null -> r.stopped + if (r.pending > 0) " В очереди пакетов: ${r.pending}." else ""
            r.receiverOutdated -> "приёмник устарел — обновите и перезапустите его"
            !r.ok -> "есть ошибки по части типов — подробности после «Синхронизировать сейчас»"
            else -> {
                val n = r.outcomes.sumOf { it.records } + r.outcomes.sumOf { it.points }
                val q = if (r.fromQueue > 0) ", из очереди пакетов ${r.fromQueue}" else ""
                if (n == 0 && r.fromQueue == 0) "новых данных нет" else "отправлено записей и точек: $n$q"
            }
        }
    }
}
