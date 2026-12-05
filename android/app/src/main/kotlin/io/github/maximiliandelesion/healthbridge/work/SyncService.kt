package io.github.maximiliandelesion.healthbridge.work

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import io.github.maximiliandelesion.healthbridge.MainActivity
import io.github.maximiliandelesion.healthbridge.R
import io.github.maximiliandelesion.healthbridge.sync.ConnMode
import io.github.maximiliandelesion.healthbridge.sync.SyncRunner
import io.github.maximiliandelesion.healthbridge.sync.SyncStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.Duration
import java.time.Instant

/**
 * «Синхронизировать в фоне надёжно» (ТЗ A-10, A-11): служба переднего плана с уведомлением держит слушатель
 * сети (NetworkCallback) в живом процессе. Появилась подходящая сеть ([NetRules]: для ПК — домашний Wi-Fi, для
 * сервера — любая) — синхронизация сразу, без WorkManager и без широковещательных событий, которые One UI может
 * не доставить закрытому приложению. Тип службы — connectedDevice
 * (связь с ПК по сети; ограничения по времени, как у dataSync, у него нет).
 */
class SyncService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var wifiJob: Job? = null
    private val log by lazy { BgLog.of(this) }
    /** Подключение и «через мобильный», под которые зарегистрирован слушатель; сменились — слушатель заново. */
    private var mode: ConnMode = ConnMode.PC
    private var cellular: Boolean = true
    /** Сети, подходящие под правило подключения, которые сейчас есть (onAvailable/onLost могут прийти по нескольким). */
    private val nets = mutableSetOf<Network>()
    private val online: Boolean get() = synchronized(nets) { nets.isNotEmpty() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        mode = SyncStore(this).mode // заголовок уведомления — по выбранному подключению с первого показа
        try {
            val n = notification(NetRules.waitText(mode))
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            else startForeground(NOTIFICATION_ID, n)
        } catch (e: Exception) {
            // Android 12+: из фона службу переднего плана можно запустить, только если снята оптимизация батареи.
            log.add(SRC, "не запустилась: ${e.javaClass.simpleName} — снимите оптимизацию батареи", BgLog.Level.E, 2)
            stopSelf()
            return
        }
        running = true
        instance = this
        log.add(SRC, "запущена")
        registerWifi()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val store = SyncStore(this)
        if (store.endpoint == null || !store.autoEnabled || !store.reliableEnabled) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (running && (store.mode != mode || store.cellularAllowed != cellular)) {
            callback?.let { runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } }
            callback = null
            synchronized(nets) { nets.clear() }
            registerWifi() // ставит новые mode и cellular — заголовок уведомления тоже сменится
            refreshStatus()
        }
        return START_STICKY // система убила — перезапустит
    }

    override fun onDestroy() {
        running = false
        if (instance === this) instance = null
        callback?.let { runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } }
        callback = null
        scope.cancel()
        log.add(SRC, "остановлена")
        super.onDestroy()
    }

    private fun registerWifi() {
        val store = SyncStore(this)
        mode = store.mode
        cellular = store.cellularAllowed
        val request = NetRules.request(mode, cellular)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                synchronized(nets) { nets.add(network) }
                SyncStore(this@SyncService).wifiEventAt = Instant.now()
                refreshStatus() // уже не «ждёт сеть», даже если синхронизация ниже будет пропущена
                wifiJob?.cancel()
                wifiJob = scope.launch { onWifi() }
            }

            override fun onLost(network: Network) {
                val left = synchronized(nets) { nets.remove(network); nets.isNotEmpty() }
                if (left) return // другая подходящая сеть осталась
                wifiJob?.cancel()
                refreshStatus()
            }
        }
        try {
            getSystemService(ConnectivityManager::class.java).registerNetworkCallback(request, cb)
            callback = cb
        } catch (e: RuntimeException) {
            log.add(SRC, "слушатель сети не зарегистрирован: ${e.javaClass.simpleName}", BgLog.Level.E, 1)
        }
    }

    /** Сеть появилась: синхронизировать; адресат не ответил — ещё две попытки, пока сеть не пропала. */
    private suspend fun onWifi() {
        val store = SyncStore(this)
        val net = if (mode == ConnMode.SERVER) "сеть" else "Wi-Fi"
        // Слушатель срабатывает и при запуске службы, если сеть уже есть: сразу после удачной синхронизации — не надо.
        val recent = store.lastOkAt?.let { Duration.between(it, Instant.now()) < Duration.ofMinutes(1) } == true
        if (recent && SyncRunner.outbox(this).size == 0) {
            log.add(SRC, "$net: пропуск — синхронизация была меньше минуты назад")
            refreshStatus()
            return
        }
        log.add(SRC, (if (mode == ConnMode.SERVER) "сеть появилась" else "Wi-Fi подключён") + "; ${BgLog.network(this)}")
        delay(3_000) // адрес и маршрут после подключения
        for ((i, pause) in RETRY_PAUSES.withIndex()) {
            if (pause > 0) delay(pause)
            val retry = syncOnce(if (i == 0) net else "$net, повтор ${i}")
            if (!retry) return
        }
    }

    /** true — ПК не найден, стоит повторить. */
    private suspend fun syncOnce(why: String): Boolean {
        val pm = getSystemService(PowerManager::class.java)
        val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HealthBridge:sync").apply { acquire(10 * 60_000L) }
        try {
            val server = mode == ConnMode.SERVER
            update(if (server) "Отправка на сервер…" else "Отправка на ПК…")
            val report = SyncRunner.run(this, dryRun = false, background = true, source = "служба, $why")
            if (report == null) {
                log.add(SRC, "$why: пропуск — уже идёт другая синхронизация")
                refreshStatus() // та синхронизация по окончании сама обновит уведомление (refresh)
                return false
            }
            val text = SyncWorker.shortText(report)
            log.add(SRC, "$why: $text", SyncWorker.levelOf(report))
            SyncStore(this).autoStatus = "${SyncWorker.now()} (служба, $why) — $text"
            if (report.retryLater) update(if (server) "Сервер не ответил — повторю" else "ПК не найден — повторю")
            else refreshStatus()
            if (!report.retryLater) SyncScheduler.followUp(this)
            return report.retryLater
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            log.add(SRC, "$why: ошибка ${e.javaClass.simpleName}", BgLog.Level.E)
            update(if (mode == ConnMode.SERVER) "Ошибка отправки на сервер — повторю" else "Ошибка отправки на ПК — повторю")
            return true
        } finally {
            if (wl.isHeld) wl.release()
        }
    }

    /** Текст уведомления по состоянию, а не по последнему шагу: нет сети — «ждёт», есть — время последней отправки. */
    private fun refreshStatus() {
        update(NetRules.statusText(mode, online, SyncStore(this).lastOkAt, Instant.now()))
    }

    private fun update(text: String) {
        runCatching { getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(text)) }
    }

    private fun notification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            // Каждый раз: у уже созданного канала так обновится имя (было «Связь с ПК», а бывает и сервер).
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Фоновая отправка", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Пока уведомление есть, HealthBridge отправляет данные, как только появляется подходящая сеть"
                setShowBadge(false)
            })
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(if (mode == ConnMode.SERVER) "HealthBridge: связь с сервером" else "HealthBridge: связь с ПК")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    companion object {
        private const val SRC = "служба"
        private const val CHANNEL = "connection"
        private const val NOTIFICATION_ID = 18
        private val RETRY_PAUSES = longArrayOf(0, 60_000, 180_000)

        @Volatile
        var running = false
            private set

        @Volatile
        private var instance: SyncService? = null

        /**
         * Синхронизация закончилась (с экрана, по расписанию, из службы): обновить текст уведомления службы,
         * иначе в нём остаётся последний шаг («Ждёт сеть», «Отправка…»).
         */
        fun refresh() {
            instance?.refreshStatus()
        }

        /** Запустить или остановить службу по настройкам. [source] — для журнала, если запуск не разрешён. */
        fun ensure(context: Context, source: String) {
            val app = context.applicationContext
            val store = SyncStore(app)
            val want = store.endpoint != null && store.autoEnabled && store.reliableEnabled
            if (!want) {
                if (running) app.stopService(Intent(app, SyncService::class.java))
                return
            }
            if (running) {
                // Подключение или «через мобильный» могли смениться — onStartCommand перерегистрирует слушатель.
                // Обычный startService: у работающей службы переднего плана нет фоновых ограничений.
                runCatching { app.startService(Intent(app, SyncService::class.java)) }
                return
            }
            try {
                ContextCompat.startForegroundService(app, Intent(app, SyncService::class.java))
            } catch (e: Exception) {
                BgLog.of(app).add(SRC, "не запущена ($source): ${e.javaClass.simpleName} — снимите оптимизацию батареи", BgLog.Level.E, 2)
            }
        }
    }
}
