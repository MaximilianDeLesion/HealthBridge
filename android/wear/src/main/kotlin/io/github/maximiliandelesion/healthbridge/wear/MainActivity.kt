package io.github.maximiliandelesion.healthbridge.wear

import android.app.Activity
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Экран на часах: заряд, когда он последний раз ушёл на телефон, связь с телефоном, кнопка «Отправить сейчас».
 * Открыть приложение один раз после установки нужно, чтобы поставить фоновые проверки.
 */
class MainActivity : Activity() {
    private val io = Executors.newSingleThreadExecutor()
    private lateinit var level: TextView
    private lateinit var state: TextView
    private lateinit var sent: TextView
    private lateinit var phone: TextView
    private lateinit var button: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        level = findViewById(R.id.level)
        state = findViewById(R.id.state)
        sent = findViewById(R.id.sent)
        phone = findViewById(R.id.phone)
        button = findViewById(R.id.send)
        button.setOnClickListener { check(force = true) }
        BatteryWork.ensure(this)
    }

    override fun onResume() {
        super.onResume()
        show(BatteryCheck.read(this), null)
        io.execute {
            val connected = BatteryCheck.phoneConnected(this)
            runOnUiThread { showPhone(connected) }
        }
    }

    override fun onDestroy() {
        io.shutdown()
        super.onDestroy()
    }

    private fun check(force: Boolean) {
        button.isEnabled = false
        button.text = "Отправляю…"
        io.execute {
            val r = BatteryCheck.run(this, force)
            val connected = BatteryCheck.phoneConnected(this)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                button.isEnabled = true
                button.text = "Отправить сейчас"
                show(r.reading, r.error)
                showPhone(connected)
            }
        }
    }

    private fun show(r: BatteryReading?, error: String?) {
        val store = WearStore(this)
        level.text = r?.let { "${it.level} %" } ?: "— %"
        state.text = when {
            r == null -> "Заряд не прочитан"
            r.charging -> "На зарядке"
            else -> "Порог телефона: ${store.threshold} %"
        }
        val last = store.lastSent
        val err = error ?: store.lastError
        sent.text = when {
            err != null -> "Ошибка отправки: $err"
            last == null -> "Ещё не отправлялось"
            else -> "Отправлено ${fmt(last.atMs)}: ${last.level} %"
        }
    }

    private fun showPhone(connected: Boolean?) {
        phone.text = when (connected) {
            true -> "Телефон на связи"
            false -> "Телефон не на связи — отправится позже"
            null -> "Связь с телефоном не проверить"
        }
    }

    private fun fmt(ms: Long): String {
        val today = System.currentTimeMillis() - ms < 20L * 60 * 60 * 1000
        return SimpleDateFormat(if (today) "HH:mm" else "d MMM HH:mm", Locale.forLanguageTag("ru")).format(Date(ms))
    }
}
