package io.github.maximiliandelesion.healthbridge.ui

import com.github.takahirom.roborazzi.captureRoboImage
import io.github.maximiliandelesion.healthbridge.diag.Banner
import io.github.maximiliandelesion.healthbridge.diag.ChainStep
import io.github.maximiliandelesion.healthbridge.diag.StepAction
import io.github.maximiliandelesion.healthbridge.diag.StepStatus
import io.github.maximiliandelesion.healthbridge.report.Category
import io.github.maximiliandelesion.healthbridge.report.DeviceInfo
import io.github.maximiliandelesion.healthbridge.report.HcStatus
import io.github.maximiliandelesion.healthbridge.report.HealthConnectInfo
import io.github.maximiliandelesion.healthbridge.report.SamsungHealthInfo
import io.github.maximiliandelesion.healthbridge.report.TypeEntry
import io.github.maximiliandelesion.healthbridge.report.TypeStatus
import io.github.maximiliandelesion.healthbridge.sdkprobe.SdkConnection
import io.github.maximiliandelesion.healthbridge.sdkprobe.SdkConnectionStatus
import io.github.maximiliandelesion.healthbridge.sdkprobe.SdkScanResult
import io.github.maximiliandelesion.healthbridge.sdkprobe.SdkTypeEntry
import io.github.maximiliandelesion.healthbridge.sdkprobe.SdkTypeStatus
import io.github.maximiliandelesion.healthbridge.sdkprobe.SportEntry
import io.github.maximiliandelesion.healthbridge.sync.ConnMode
import io.github.maximiliandelesion.healthbridge.sync.PcLink
import io.github.maximiliandelesion.healthbridge.sync.ServerLink
import io.github.maximiliandelesion.healthbridge.ui.theme.HealthBridgeTheme
import io.github.maximiliandelesion.healthbridge.watch.WatchAlertSettings
import io.github.maximiliandelesion.healthbridge.watch.WatchReading
import io.github.maximiliandelesion.healthbridge.work.BgLog
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Instant
import java.util.TimeZone

/**
 * Снимки всех экранов (S9) на JVM, без телефона: светлая и тёмная тема, ширина телефона и раскрытого Fold.
 * Все данные выдуманы (демо). Запись: gradlew testDebugUnitTest -PrecordShots --tests "*ScreenshotTest" → <папка сборки>/outputs/roborazzi/.
 * В обычном прогоне тестов (CI) экраны только отрисовываются — проверка, что ни один не падает.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
// API 34: Robolectric для 35+ требует Java 21, а сборка — на JDK 17. На вид экранов Compose это не влияет.
@Config(sdk = [34])
class ScreenshotTest(private val shot: Shot) {

    data class Shot(
        val name: String,
        val widthDp: Int,
        val heightDp: Int,
        val dark: Boolean,
        val tab: Tab,
        val paired: Boolean = true,
        val sources: Boolean = false,
        val debugTab: Int = 0,
        /** S10b: подключение «Сервер» и подэкран «Подключение». */
        val server: Boolean = false,
        val connection: Boolean = false,
    ) {
        override fun toString() = name
    }

    @Test
    fun screen() {
        TimeZone.setDefault(TimeZone.getTimeZone("Europe/Moscow"))
        RuntimeEnvironment.setQualifiers("w${shot.widthDp}dp-h${shot.heightDp}dp-" + (if (shot.dark) "night" else "notnight") + "-xxhdpi")
        val dir = System.getProperty("hb.shots.dir") ?: "build/outputs/roborazzi"
        captureRoboImage("$dir/${shot.name}.png") {
            HealthBridgeTheme(dark = shot.dark) {
                HealthBridgeApp(
                    Demo.model(shot.paired, shot.server), startTab = shot.tab, startSources = shot.sources, startDebugTab = shot.debugTab,
                    startConnection = shot.connection,
                )
            }
        }
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun shots(): List<Array<Any>> {
            val phone = listOf(
                Shot("phone-01-summary", 390, 1300, false, Tab.SUMMARY),
                Shot("phone-02-sync", 390, 2150, false, Tab.SYNC),
                Shot("phone-03-pairing", 390, 1500, false, Tab.SYNC, paired = false),
                Shot("phone-04-debug-chain", 390, 1900, false, Tab.DEBUG),
                Shot("phone-05-debug-log", 390, 1250, false, Tab.DEBUG, debugTab = 1),
                Shot("phone-06-settings", 390, 1300, false, Tab.SETTINGS),
                Shot("phone-07-sources", 390, 2500, false, Tab.SETTINGS, sources = true),
                Shot("phone-08-server-pairing", 390, 1500, false, Tab.SYNC, paired = false, server = true),
                Shot("phone-09-server-sync", 390, 2150, false, Tab.SYNC, server = true),
                Shot("phone-10-connection", 390, 1500, false, Tab.SETTINGS, server = true, connection = true),
                Shot("phone-11-debug-server", 390, 1900, false, Tab.DEBUG, server = true),
                Shot("phone-12-summary-server", 390, 1300, false, Tab.SUMMARY, server = true),
                // 1.3.1: «Часы» с закреплением и «Уведомления» со свёрнутым статусом службы.
                Shot("phone-13-settings-server", 390, 2600, false, Tab.SETTINGS, server = true),
            )
            val fold = listOf(
                Shot("fold-01-summary", 840, 900, false, Tab.SUMMARY),
                Shot("fold-02-sync", 840, 1300, false, Tab.SYNC),
                Shot("fold-03-pairing", 840, 1000, false, Tab.SYNC, paired = false),
                Shot("fold-04-debug", 840, 1500, false, Tab.DEBUG),
                Shot("fold-05-settings", 840, 2300, false, Tab.SETTINGS),
                // Реальная высота раскрытого Fold: колонки прокручиваются каждая сама.
                Shot("fold-06-debug-screen", 840, 760, false, Tab.DEBUG),
                Shot("fold-07-settings-screen", 840, 760, false, Tab.SETTINGS),
                Shot("fold-08-connection", 840, 1300, false, Tab.SETTINGS, server = true, connection = true),
                Shot("fold-09-server-sync", 840, 1300, false, Tab.SYNC, server = true),
                Shot("fold-10-server-pairing", 840, 1000, false, Tab.SYNC, paired = false, server = true),
            )
            return (phone + fold).flatMap { s ->
                listOf(s.copy(name = "${s.name}-light"), s.copy(name = "${s.name}-dark", dark = true))
            }.map { arrayOf<Any>(it) }
        }
    }
}

/** Выдуманные данные для снимков. Значений здоровья здесь нет — только счётчики и статусы, как в приложении. */
object Demo {
    private val t = Instant.parse("2030-01-15T11:32:00Z").toEpochMilli()
    private const val FP = "3f2a91c07b44e1d90a6c5e27b8f34d10aa55cc33dd44ee55ff6600112233aabb"

    private val steps = listOf(
        ChainStep(1, "Wi-Fi", StepStatus.OK, t, "домашняя сеть · 192.168.1.34"),
        ChainStep(
            2, "Разрешения", StepStatus.WARN, t,
            "Samsung Health: 15 из 15 типов · локальная сеть: да · уведомления: нет · батарея: без ограничений",
            "Уведомления выключены — не видно, работает ли служба «HealthBridge: связь с ПК».",
            "Разрешите уведомления (служба работает и без них).", StepAction.NOTIFICATIONS,
        ),
        ChainStep(3, "Источники данных", StepStatus.OK, t, "Samsung Health Data SDK, Health Connect"),
        ChainStep(4, "Чтение", StepStatus.OK, t, "прочитано записей 4, точек 1824 по 15 типам за 2,1 с"),
        ChainStep(5, "Поиск ПК", StepStatus.OK, t, "192.168.1.20:8765 по последнему адресу"),
        ChainStep(6, "Связь и сопряжение", StepStatus.OK, t, "DEMO-PC, протокол 1, приёмник 1.0.0"),
        ChainStep(7, "Сборка пакета", StepStatus.OK, t, "пакетов 3, 41 КБ"),
        ChainStep(8, "Отправка", StepStatus.OK, t, "отправлено пакетов 3"),
        ChainStep(9, "Подтверждение ПК", StepStatus.OK, t, "принято 1828, повторов 0"),
        ChainStep(10, "MCP на ПК", StepStatus.OK, t, "Claude Desktop подключён"),
    )

    private fun line(time: String, level: BgLog.Level, step: Int?, source: String, text: String) =
        BgLog.Line("$time · ${level.mark}${step ?: ""} · $source · $text", time, level, step, source, text)

    private val log = listOf(
        line("15.01 14:32", BgLog.Level.I, 9, "служба", "ПК подтвердил пакетов 3"),
        line("15.01 14:32", BgLog.Level.I, 8, "служба", "отправлено пакетов 3, 41 КБ"),
        line("15.01 14:32", BgLog.Level.I, 7, "служба", "собрано пакетов 3"),
        line("15.01 14:32", BgLog.Level.I, 4, "служба", "прочитано типов 15"),
        line("15.01 14:31", BgLog.Level.I, 5, "служба", "ПК найден по mDNS"),
        line("15.01 14:31", BgLog.Level.I, 1, "служба", "Wi-Fi подключён"),
        line("15.01 13:10", BgLog.Level.W, 2, "экран", "уведомления выключены"),
        line("15.01 12:47", BgLog.Level.E, 5, "фон", "ПК не ответил, попытка 1"),
        line("15.01 12:47", BgLog.Level.I, 5, "фон", "следующая проверка через 15 мин"),
        line("15.01 12:32", BgLog.Level.I, 9, "фон", "ПК подтвердил пакетов 1"),
    )

    private val lastSync = LastSync(
        t,
        listOf(
            TypeCount("sdk.EXERCISE", "Тренировки", 2, 0),
            TypeCount("sdk.SLEEP", "Сон", 1, 0),
            TypeCount("sdk.HEART_RATE", "Пульс", 0, 1440),
            TypeCount("sdk.BLOOD_OXYGEN", "SpO2", 0, 288),
            TypeCount("sdk.STEPS", "Шаги", 0, 96),
            TypeCount("sdk.ENERGY_SCORE", "Energy score", 1, 0),
            TypeCount("sdk.WATER_INTAKE", "Вода", 0, 0),
        ),
    )

    private fun hc(id: String, title: String, cat: Category, status: TypeStatus, records: Long? = null, expected: Boolean = true) =
        TypeEntry(
            id, title, cat, expected, status, permissionGranted = status != TypeStatus.NO_PERMISSION, records = records,
            firstDate = records?.let { "2029-12-16" }, lastDate = records?.let { "2030-01-15" },
            origins = records?.let { mapOf("com.example.demo" to it) } ?: emptyMap(),
        )

    private val catalog = CatalogUiState(
        appVersion = "1.1.0",
        device = DeviceInfo("samsung", "Демо-устройство", "17", 37),
        healthConnect = HealthConnectInfo(
            HcStatus.AVAILABLE, packages = mapOf("com.android.healthconnect.controller" to "17"),
            backgroundReadGranted = true, historyReadGranted = true,
        ),
        samsungHealth = SamsungHealthInfo(installed = true, versionName = "6.31.0", meetsDataSdkMinVersion = true),
        types = listOf(
            hc("ExerciseSession", "Тренировки", Category.WORKOUTS, TypeStatus.HAS_DATA, 42),
            hc("HeartRate", "Пульс", Category.HEART, TypeStatus.HAS_DATA, 310),
            hc("RestingHeartRate", "Пульс покоя", Category.HEART, TypeStatus.NO_DATA),
            hc("SleepSession", "Сон", Category.SLEEP, TypeStatus.NO_DATA),
            hc("Steps", "Шаги", Category.ACTIVITY, TypeStatus.HAS_DATA, 30),
            hc("Distance", "Дистанция", Category.ACTIVITY, TypeStatus.HAS_DATA, 28, expected = false),
            hc("Weight", "Вес", Category.BODY, TypeStatus.HAS_DATA, 6),
            hc("Hydration", "Вода", Category.NUTRITION, TypeStatus.NO_DATA),
            hc("Nutrition", "Питание", Category.NUTRITION, TypeStatus.NO_PERMISSION),
            hc("OxygenSaturation", "SpO2", Category.OTHER, TypeStatus.NO_DATA),
        ),
    )

    private val sdkTypes = listOf("Тренировки", "Сон", "Пульс", "SpO2", "Температура кожи", "Energy score", "Шаги", "Сводка активности",
        "Этажи", "Состав тела", "Вода", "Питание", "Давление", "Температура тела", "Глюкоза")

    private val sdk = SdkProbeUiState(
        included = true, sdkVersion = "1.1.0",
        connection = SdkConnection(SdkConnectionStatus.CONNECTED, granted = sdkTypes),
        scan = SdkScanResult(
            sdkTypes.mapIndexed { i, n ->
                SdkTypeEntry("t$i", n, if (i == 14) SdkTypeStatus.EMPTY else SdkTypeStatus.HAS_DATA, records = if (i == 14) 0 else 10 + i * 7)
            },
            sports = listOf(SportEntry("running", 12), SportEntry("swimming", 5, withSwimmingLog = 5)),
        ),
    )

    private const val SRV = "https://hb.demo.example"

    private val serverSteps = listOf(
        ChainStep(1, "Сеть", StepStatus.OK, t, "мобильная сеть с тарификацией, включён VPN"),
        ChainStep(2, "Разрешения", StepStatus.OK, t, "Samsung Health: 15 из 15 типов · уведомления: да · батарея: без ограничений"),
        ChainStep(3, "Источники данных", StepStatus.OK, t, "Samsung Health Data SDK, Health Connect"),
        ChainStep(4, "Чтение", StepStatus.OK, t, "прочитано записей 4, точек 1824 по 15 типам за 2,1 с"),
        ChainStep(5, "Адрес сервера", StepStatus.OK, t, "$SRV — ответил за 0,4 с"),
        ChainStep(6, "Связь и сопряжение", StepStatus.OK, t, "DEMO-VPS: приёмник 1.2.0, протокол 1, сертификат проверен системой, телефон узнан"),
        ChainStep(7, "Сборка пакета", StepStatus.OK, t, "пакетов 3, 41 КБ"),
        ChainStep(8, "Отправка", StepStatus.OK, t, "отправлено пакетов 3, ответ 200"),
        ChainStep(9, "Подтверждение сервера", StepStatus.OK, t, "принято 1828, повторов 0"),
        ChainStep(
            10, "MCP на сервере", StepStatus.WARN, t, "MCP: отвечает, требует вход (401); вызов Claude не было",
            "Claude ещё ни разу не обращался к данным.", "Добавьте в Claude свой коннектор $SRV/mcp (Настройки → Коннекторы) и войдите паролем владельца.",
        ),
    )

    fun model(paired: Boolean, server: Boolean = false): AppModel {
        if (server) return serverModel(paired)
        val sync = if (paired) SyncUiState(
            sdkIncluded = true,
            paired = PcLink("192.168.1.20", 8765, FP, "DEMO-PC", "demo"),
            host = "192.168.1.20", days = "30",
            autoStatus = "15.01 14:32 · успешно", wifiEventAt = "15.01 13:58", nextCheckAt = "15.01 14:47",
            serviceRunning = true, summary = "Синхронизация, 2030-01-15 14:32\nSamsung SDK: подключено\n• Тренировки: записей 2, принято 2, повторов 0",
        ) else SyncUiState(
            sdkIncluded = true, host = "192.168.1.20", key = "K7QD2MXA", checkedFp = FP, checkedName = "DEMO-PC",
            message = "ПК найден: DEMO-PC, протокол 1, приёмник 1.0.0",
        )
        val debug = DebugUiState(
            steps = if (paired) steps else steps.take(4) + steps.drop(4).map { it.copy(status = StepStatus.WAITING, atMs = null, detail = "ещё не выполнялся") },
            banner = if (paired) Banner(StepStatus.WARN, "Работает, но есть замечание — шаг 2. Разрешения: уведомления выключены", "Последняя синхронизация 15.01 14:32")
            else Banner(StepStatus.WAITING, "Цепочка ещё не проверялась", "Нажмите «Проверить ПК» или «Пробный прогон»."),
            log = log, logTotal = 396, lastSync = if (paired) lastSync else null,
        )
        return AppModel(catalog, noCatalog, sdk, noSdk, sync, noSync, debug, noDebug, watch(paired))
    }

    /** Подключение «Сервер»; ПК тоже сопряжён (запасной вариант) — видно на подэкране «Подключение». */
    private fun serverModel(paired: Boolean): AppModel {
        val pc = PcLink("192.168.1.20", 8765, FP, "DEMO-PC", "demo")
        val sync = if (paired) SyncUiState(
            sdkIncluded = true, mode = ConnMode.SERVER, paired = pc,
            server = ServerLink(SRV, "DEMO-VPS", "demo"), days = "30", statusNotification = false,
            autoStatus = "15.01 14:32 (служба, сеть) — отправлено записей и точек: 1828", wifiEventAt = "15.01 13:58", nextCheckAt = "15.01 14:47",
            serviceRunning = true, summary = "Синхронизация, 2030-01-15 14:32",
        ) else SyncUiState(
            sdkIncluded = true, mode = ConnMode.SERVER, paired = pc, serverUrl = SRV, key = "K7QD2MXA",
        )
        val debug = DebugUiState(
            steps = if (paired) serverSteps else serverSteps.take(4) + serverSteps.drop(4).map { it.copy(status = StepStatus.WAITING, atMs = null, detail = "ещё не выполнялся", problem = null, hint = null) },
            banner = if (paired) Banner(StepStatus.WARN, "Работает, но есть замечание — шаг 10. MCP на сервере: Claude ещё ни разу не обращался к данным.",
                "Добавьте в Claude свой коннектор $SRV/mcp.")
            else Banner(StepStatus.WAITING, "Цепочка ещё не проверялась", "Нажмите «Проверить сервер» или «Пробный прогон»."),
            log = log, logTotal = 396, lastSync = if (paired) lastSync else null,
        )
        return AppModel(catalog, noCatalog, sdk, noSdk, sync, noSync, debug, noDebug, watch(paired, low = true))
    }

    /** S8: заряд часов (демо). Сопряжён — заряд есть (на сервере — ниже порога), не сопряжён — часы ещё не присылали. */
    private fun watch(paired: Boolean, low: Boolean = false) = WatchUiState(
        last = if (!paired) null else WatchReading(if (low) 17 else 64, false, t - 12 * 60_000, t - 11 * 60_000, "change"),
        settings = WatchAlertSettings(threshold = 20, pinned = low),
        alertActive = paired && low,
        nowMs = t,
    )

    private val noCatalog = CatalogActions({}, {}, {}, {}, {})
    private val noSdk = SdkProbeActions({}, {}, {}, {}, {}, {})
    private val noSync = SyncActions({}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {})
    private val noDebug = DebugActions({}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {}, {})
}
