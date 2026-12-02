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
        val via = when {
            SyncScheduler.TAG_WIFI in tags -> "работа Wi-Fi"
            SyncScheduler.TAG_PERIODIC in tags -> "по расписанию"
            SyncScheduler.TAG_FOLLOWUP in tags -> "повтор после Wi-Fi"
            else -> "фон"
        }
        if (store.pc == null || !store.autoEnabled) {
            log.add(via, "пропуск: автосинхронизация выключена или ПК не сопряжён")
            return Result.success()
        }
        log.add(via, "запущена, попытка ${runAttemptCount + 1}; ${BgLog.network(applicationContext)}")
        SyncService.ensure(applicationContext, via) // надёжный режим: служба могла быть остановлена системой
        val report = try {
            SyncRunner.run(applicationContext, dryRun = false, background = true)
        } catch (e: kotlinx.coroutines.CancellationException) {
            val reason = if (Build.VERSION.SDK_INT >= 31) " (причина ${stopReason})" else ""
            log.add(via, "остановлена системой$reason")
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "background sync failed: ${e.javaClass.simpleName}")
            store.autoStatus = "${now()} — ошибка ${e.javaClass.simpleName}"
            log.add(via, "ошибка ${e.javaClass.simpleName}")
            return retryOrGiveUp()
        }
        if (report == null) { // идёт синхронизация с экрана или из службы
            log.add(via, "пропуск: уже идёт другая синхронизация")
            return Result.success()
        }
        store.autoStatus = "${now()} ($via) — ${shortText(report)}"
        log.add(via, shortText(report) + if (report.retryLater && runAttemptCount + 1 < MAX_RETRIES) " Повтор позже." else "")
        Log.i(TAG, "background sync ok=${report.ok} pending=${report.pending} retry=${report.retryLater}")
        if (report.retryLater) return retryOrGiveUp()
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
            .setContentTitle("HealthBridge: отправка на ПК")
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

        /** Одна строка для экрана: без значений здоровья, только итог. */
        fun shortText(r: SyncReport): String = when {
            r.error != null -> r.error
            r.stopped != null -> r.stopped + if (r.pending > 0) " В очереди пакетов: ${r.pending}." else ""
            r.receiverOutdated -> "приёмник на ПК устарел — перезапустите его"
            !r.ok -> "есть ошибки по части типов — подробности после «Синхронизировать сейчас»"
            else -> {
                val n = r.outcomes.sumOf { it.records } + r.outcomes.sumOf { it.points }
                val q = if (r.fromQueue > 0) ", из очереди пакетов ${r.fromQueue}" else ""
                if (n == 0 && r.fromQueue == 0) "новых данных нет" else "отправлено записей и точек: $n$q"
            }
        }
    }
}
