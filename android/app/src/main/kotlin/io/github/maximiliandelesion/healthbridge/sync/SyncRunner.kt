package io.github.maximiliandelesion.healthbridge.sync

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import kotlinx.coroutines.sync.Mutex
import java.io.File
import java.time.Instant

/**
 * Единая точка запуска синхронизации — для кнопки на экране и для фоновой работы (WorkManager).
 * Один прогон за раз (замок); перед отправкой ПК ищется по последнему адресу и по mDNS (A-13, A-15).
 */
object SyncRunner {
    private val mutex = Mutex()

    val busy: Boolean get() = mutex.isLocked

    fun outbox(context: Context) = Outbox(File(context.applicationContext.noBackupFilesDir, "outbox"))

    /** [background] = true: если прогон уже идёт (например, с экрана), вернуть null и не ждать. */
    suspend fun run(
        context: Context,
        dryRun: Boolean,
        forceReconcile: Boolean = false,
        background: Boolean = false,
        onProgress: (SyncProgress) -> Unit = {},
    ): SyncReport? {
        if (background) {
            if (!mutex.tryLock()) return null
        } else {
            mutex.lock()
        }
        try {
            val app = context.applicationContext
            val store = SyncStore(app)
            val outbox = outbox(app)
            val startedAt = Instant.now()
            if (!dryRun) {
                val link = store.pc ?: return SyncReport(dryRun, startedAt, "—", emptyList(), "ПК не сопряжён")
                onProgress(SyncProgress(0, 0, "Поиск ПК"))
                when (val l = PcLocator(NsdFinder(app)).locate(link)) {
                    is Located.NotFound -> return SyncReport(dryRun, startedAt, "—", emptyList(), pending = outbox.size,
                        stopped = l.reason, retryLater = true)
                    is Located.Found -> if (l.moved) store.pc = l.link
                }
            }
            val hc = if (HealthConnectClient.getSdkStatus(app) == HealthConnectClient.SDK_AVAILABLE) HealthConnectClient.getOrCreate(app) else null
            val report = SyncEngine(store, SamsungSdkSource.create(app), hc, outbox).run(dryRun, forceReconcile, onProgress)
            if (!dryRun && report.ok) store.lastOkAt = report.startedAt
            return report
        } finally {
            mutex.unlock()
        }
    }
}
