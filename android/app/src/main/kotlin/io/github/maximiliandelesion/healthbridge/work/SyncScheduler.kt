package io.github.maximiliandelesion.healthbridge.work

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import io.github.maximiliandelesion.healthbridge.sync.ConnMode
import io.github.maximiliandelesion.healthbridge.sync.SyncRunner
import io.github.maximiliandelesion.healthbridge.sync.SyncStore
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

/**
 * Автосинхронизация (ТЗ A-10), два независимых пути:
 * - слушатель сети с PendingIntent: событие «сеть появилась» приходит, даже когда приложение закрыто;
 * - периодическая работа раз в [PERIOD] с условием по сети. Если интервал истёк, пока подходящей сети не было,
 *   система запускает её сразу при появлении сети — без всякого события (JobScheduler).
 * Сеть по подключению ([NetRules]): ПК — Wi-Fi без тарификации; сервер — любая сеть с интернетом
 * (без мобильной, если она выключена настройкой).
 */
object SyncScheduler {
    private const val TAG = "HealthBridgeWork"
    const val WORK_WIFI = "sync-wifi"
    const val WORK_PERIODIC = "sync-periodic"
    const val WORK_FOLLOWUP = "sync-followup"
    const val TAG_WIFI = "wifi"
    const val TAG_PERIODIC = "periodic"
    const val TAG_FOLLOWUP = "followup"
    /** Через столько после синхронизации по Wi-Fi — ещё одна: данные с часов доходят до телефона не сразу. */
    val FOLLOWUP_DELAY: Duration = Duration.ofMinutes(20)
    /** Минимум WorkManager. Дома прогон без новых данных — hello и readChanges, секунды. */
    val PERIOD: Duration = Duration.ofMinutes(15)

    private fun constraints(store: SyncStore): Constraints =
        Constraints.Builder().setRequiredNetworkType(NetRules.networkType(store.mode, store.cellularAllowed)).build()

    /** Включить или выключить расписание и слушатель сети по настройкам (вызывать при старте, после сопряжения…). */
    fun ensure(context: Context, source: String = "приложение", startService: Boolean = true) {
        val app = context.applicationContext
        val store = SyncStore(app)
        if (store.endpoint == null || !store.autoEnabled) {
            cancel(app)
            return
        }
        if (startService) SyncService.ensure(app, source)
        val periodic = PeriodicWorkRequestBuilder<SyncWorker>(PERIOD.toMinutes(), TimeUnit.MINUTES)
            .setConstraints(constraints(store))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5, TimeUnit.MINUTES)
            .addTag(TAG_PERIODIC)
            .build()
        // UPDATE: интервал и условие по сети (смена подключения, «через мобильный») меняются без сброса расписания.
        WorkManager.getInstance(app).enqueueUniquePeriodicWork(WORK_PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, periodic)
        registerNetworkTrigger(app, store)
    }

    fun cancel(context: Context) {
        val app = context.applicationContext
        val wm = WorkManager.getInstance(app)
        wm.cancelUniqueWork(WORK_WIFI)
        wm.cancelUniqueWork(WORK_PERIODIC)
        wm.cancelUniqueWork(WORK_FOLLOWUP)
        runCatching { app.getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(pendingIntent(app)) }
        SyncService.ensure(app, "выключение")
    }

    /** Когда WorkManager запустит периодическую проверку (для экрана), или null. Не из главного потока. */
    fun nextPeriodicAt(context: Context): Instant? = runCatching {
        WorkManager.getInstance(context.applicationContext).getWorkInfosForUniqueWork(WORK_PERIODIC).get()
            .firstOrNull { it.state == WorkInfo.State.ENQUEUED }?.nextScheduleTimeMillis
            ?.takeIf { it in 1 until Long.MAX_VALUE }?.let(Instant::ofEpochMilli)
    }.getOrNull()

    /**
     * Событие «Wi-Fi подключён»: синхронизировать через WorkManager. Без пауз «недавно синхронизировали» — прогон без
     * новых данных дешёвый. Если работает служба (надёжный режим), она синхронизирует сама. Не из главного потока.
     */
    fun syncSoon(context: Context): String {
        val app = context.applicationContext
        val store = SyncStore(app)
        if (store.endpoint == null || !store.autoEnabled) return "пропуск: автосинхронизация выключена"
        if (SyncService.running) return "пропуск: синхронизирует служба"
        val wm = WorkManager.getInstance(app)
        // Уже идёт — не прерывать; ждёт повтора с паузой — заменить: сеть только что появилась.
        val running = runCatching { wm.getWorkInfosForUniqueWork(WORK_WIFI).get() }.getOrDefault(emptyList())
            .any { it.state == WorkInfo.State.RUNNING }
        if (running) return "пропуск: работа по сети уже идёт"
        val req = OneTimeWorkRequestBuilder<SyncWorker>()
            .setConstraints(constraints(store))
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5, TimeUnit.MINUTES)
            .addTag(TAG_WIFI)
            .build()
        wm.enqueueUniqueWork(WORK_WIFI, ExistingWorkPolicy.REPLACE, req)
        Log.i(TAG, "sync scheduled on network")
        return "поставлена работа по сети"
    }

    /** Ещё одна синхронизация через [FOLLOWUP_DELAY] после возвращения домой (после успешной по Wi-Fi). */
    fun followUp(context: Context) {
        val req = OneTimeWorkRequestBuilder<SyncWorker>()
            .setConstraints(constraints(SyncStore(context.applicationContext)))
            .setInitialDelay(FOLLOWUP_DELAY.toMinutes(), TimeUnit.MINUTES)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 5, TimeUnit.MINUTES)
            .addTag(TAG_FOLLOWUP)
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(WORK_FOLLOWUP, ExistingWorkPolicy.REPLACE, req)
    }

    private fun pendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context, 0, Intent(context, NetworkReceiver::class.java).setAction(NetworkReceiver.ACTION),
        // Изменяемый: система дописывает в него сведения о сети. Intent явный, поэтому это безопасно.
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
    )

    private fun registerNetworkTrigger(context: Context, store: SyncStore) {
        val request = NetRules.request(store.mode, store.cellularAllowed)
        try {
            // Повторная регистрация с тем же PendingIntent заменяет прежнюю.
            context.getSystemService(ConnectivityManager::class.java).registerNetworkCallback(request, pendingIntent(context))
        } catch (e: RuntimeException) {
            Log.w(TAG, "network callback not registered: ${e.javaClass.simpleName}")
        }
    }
}

/** Сеть появилась (слушатель сети): поставить синхронизацию в очередь WorkManager. */
class NetworkReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        SyncStore(context).wifiEventAt = Instant.now() // для экрана: пришло ли событие вообще
        val pending = goAsync()
        Thread {
            try {
                val decision = runCatching { SyncScheduler.syncSoon(context) }.getOrElse { "ошибка ${it.javaClass.simpleName}" }
                BgLog.of(context).add(if (SyncStore(context).mode == ConnMode.SERVER) "событие «сеть»" else "событие Wi-Fi", decision)
            } finally {
                pending.finish()
            }
        }.start()
    }

    companion object {
        const val ACTION = "io.github.maximiliandelesion.healthbridge.WIFI_AVAILABLE"
    }
}

/** После перезагрузки и обновления приложения слушатель сети нужно зарегистрировать заново. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val what = when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> "перезагрузка"
            Intent.ACTION_MY_PACKAGE_REPLACED -> "обновление приложения"
            else -> return
        }
        BgLog.of(context).add(what, "расписание и слушатель Wi-Fi заново")
        SyncScheduler.ensure(context, what)
        // 1.3.2: перезагрузка и обновление убирают уведомления (обновление 1.3.0 → 1.3.1 удалило канал предупреждения),
        // а отметка «уже предупредили» остаётся — проверить заряд часов заново.
        io.github.maximiliandelesion.healthbridge.watch.WatchBattery.recheck(context.applicationContext, what)
    }
}

/**
 * Какая сеть подходит для синхронизации (docs/PROTOCOL.md «Выбор подключения на телефоне»). ПК — домашний Wi-Fi без
 * тарификации, интернет не обязателен. Сервер — любая сеть с интернетом; мобильная — только если разрешена настройкой.
 * Запрос по умолчанию исключает VPN: при всегда включённом VPN событие приходит на появление сети под ним.
 */
object NetRules {
    fun networkType(mode: ConnMode, cellularAllowed: Boolean): NetworkType = when {
        mode == ConnMode.PC -> NetworkType.UNMETERED
        cellularAllowed -> NetworkType.CONNECTED
        else -> NetworkType.UNMETERED
    }

    fun request(mode: ConnMode, cellularAllowed: Boolean): NetworkRequest = when (mode) {
        ConnMode.PC -> NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) // домашняя сеть может быть без интернета
            .build()
        ConnMode.SERVER -> NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .apply { if (!cellularAllowed) addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) }
            .build()
    }

    /** Название подходящей сети для текстов: «домашний Wi-Fi» или «сеть». */
    fun waitText(mode: ConnMode): String = if (mode == ConnMode.SERVER) "Ждёт сеть" else "Ждёт домашний Wi-Fi"

    /**
     * Текст уведомления службы по состоянию: нет подходящей сети — [waitText]; есть — когда была последняя удачная
     * отправка (сегодня — время, раньше — дата и время) и куда.
     */
    fun statusText(mode: ConnMode, online: Boolean, lastOkAt: Instant?, now: Instant, zone: ZoneId = ZoneId.systemDefault()): String {
        if (!online) return waitText(mode)
        val where = if (mode == ConnMode.SERVER) "на сервер" else "на ПК"
        if (lastOkAt == null) return if (mode == ConnMode.SERVER) "Сеть есть, отправок $where ещё не было" else "Wi-Fi есть, отправок $where ещё не было"
        val at = lastOkAt.atZone(zone)
        val sameDay = at.toLocalDate() == now.atZone(zone).toLocalDate()
        val fmt = DateTimeFormatter.ofPattern(if (sameDay) "HH:mm" else "d.MM HH:mm")
        return "Последняя отправка $where — ${fmt.format(at)}"
    }
}
