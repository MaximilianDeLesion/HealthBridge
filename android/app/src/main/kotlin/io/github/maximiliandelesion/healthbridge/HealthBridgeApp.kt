package io.github.maximiliandelesion.healthbridge

import android.app.Application
import io.github.maximiliandelesion.healthbridge.work.SyncScheduler

class HealthBridgeApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Расписание и слушатель Wi-Fi (A-10); без сопряжения — ничего. Службу отсюда не запускаем: процесс часто
        // стартует ради фоновой работы, а из фона служба переднего плана не всегда разрешена (её запускают экран,
        // перезагрузка, обновление и SyncWorker).
        SyncScheduler.ensure(this, startService = false)
    }
}
