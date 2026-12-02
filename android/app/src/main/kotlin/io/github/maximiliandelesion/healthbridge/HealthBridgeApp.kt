package io.github.maximiliandelesion.healthbridge

import android.app.Application
import io.github.maximiliandelesion.healthbridge.work.SyncScheduler

class HealthBridgeApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // Расписание и слушатель Wi-Fi (A-10); без сопряжения — ничего.
        SyncScheduler.ensure(this)
    }
}
