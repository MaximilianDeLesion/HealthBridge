package io.github.maximiliandelesion.healthbridge.wear

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * Проверка заряда в фоне. Две работы WorkManager:
 * - периодическая, раз в 15 минут (меньше WorkManager не даёт; в режиме сна система сдвигает её к окнам обслуживания);
 * - разовая «на зарядку» с условием requiresCharging: срабатывает, когда часы поставили на зарядку. Рассылки
 *   POWER_CONNECTED/DISCONNECTED закрытому приложению на Android 8+ не приходят, поэтому так. Отключение зарядки
 *   заметит ближайшая периодическая проверка; она же снова ставит работу «на зарядку», когда часы не на зарядке.
 * Своих служб и будильников нет: батарея часов тратится только на эти короткие проверки.
 */
class BatteryWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val r = BatteryCheck.run(applicationContext, force = false)
        if (r.reading != null && !r.reading.charging) BatteryWork.armCharger(applicationContext)
        return Result.success() // ошибку отправки не повторяем: через 15 минут будет новая проверка
    }
}

object BatteryWork {
    private const val PERIODIC = "hb-watch-battery"
    private const val CHARGER = "hb-watch-charger"

    /** Поставить фоновые проверки (повторный вызов ничего не меняет). */
    fun ensure(context: Context) {
        val wm = WorkManager.getInstance(context)
        wm.enqueueUniquePeriodicWork(
            PERIODIC, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<BatteryWorker>(15, TimeUnit.MINUTES).build(),
        )
        armCharger(context)
    }

    /** Разовая проверка, когда часы поставят на зарядку (KEEP: уже стоит — не трогаем). */
    fun armCharger(context: Context) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            CHARGER, ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<BatteryWorker>()
                .setConstraints(Constraints.Builder().setRequiresCharging(true).build())
                .build(),
        )
    }
}

/** После перезагрузки и обновления приложения — снова поставить проверки (WorkManager помнит их и сам; это страховка). */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            BatteryWork.ensure(context)
        }
    }
}
