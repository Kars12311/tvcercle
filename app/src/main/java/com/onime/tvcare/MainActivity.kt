package com.onime.tvcare

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

class MainActivity : Activity() {

    private lateinit var log: TextView
    private lateinit var list: LinearLayout

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun say(s: String) {
        runOnUiThread { log.append(s + "\n\n") }
    }

    private fun bg(block: () -> Unit) {
        Thread {
            try {
                block()
            } catch (e: Exception) {
                say("Ошибка: ${e.message}")
            }
        }.start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(dp(48), dp(32), dp(48), dp(32))
        root.setBackgroundColor(Color.parseColor("#0A111C"))

        val title = TextView(this)
        title.text = "TV Care: чистка и ускорение"
        title.textSize = 28f
        title.setTextColor(Color.parseColor("#8FD3FF"))
        root.addView(title)

        fun btn(text: String, action: () -> Unit) {
            val b = Button(this)
            b.text = text
            b.isAllCaps = false
            b.textSize = 20f
            b.setOnClickListener { action() }
            root.addView(b)
        }

        btn("▶ Сделать всё (авто)") { doAll() }
        btn("Очистить кэш и старые загрузки") { cleanOld() }
        btn("Удалить ВСЕ файлы из «Загрузок»") { cleanDownloads(false) }
        btn("Неиспользуемые приложения (7+ дней)") { showUnused() }
        btn("Кэш других приложений (топ-10)") { showCacheHogs() }
        btn("Проверка безопасности") { bg { say(Care.auditText(this)) } }
        btn("Ускорить интерфейс (анимации)") { say(Care.speedUpUi(this)) }
        btn("Время и часовой пояс (Москва)") { fixTime() }
        btn("Настройки даты и времени") { openSettings(Settings.ACTION_DATE_SETTINGS) }
        btn("Проверка сети и скорости") { bg { say(Care.netReport(this)) } }
        btn("Быстрый DNS (Cloudflare)") { setDns("one.one.one.one") }
        btn("DNS: вернуть авто") { setDns(null) }
        btn("Обновления (Google Play)") { openPlay() }
        btn("Автоочистка раз в неделю: вкл/выкл") { toggleWeekly() }
        btn("Права и ADB-команды") { showAdb() }

        list = LinearLayout(this)
        list.orientation = LinearLayout.VERTICAL
        root.addView(list)

        log = TextView(this)
        log.textSize = 18f
        log.setTextColor(Color.parseColor("#E9F2FB"))
        log.setPadding(0, dp(16), 0, 0)
        root.addView(log)

        val scroll = ScrollView(this)
        scroll.addView(root)
        setContentView(scroll)

        say("Готов. Начните с «Сделать всё» или откройте «Права и ADB-команды».")
    }

    // ---------- Действия ----------

    private fun doAll() = bg {
        say("▶ Запуск полной настройки…")
        say("Кэш этого приложения: освобождено ${Care.fmt(Care.clearOwnCache(this))}")
        if (Care.hasFileAccess(this)) {
            val f = Care.deleteFiles(Care.oldDownloads(Care.WEEK_MS))
            say("Старые загрузки (7+ дней): освобождено ${Care.fmt(f)}")
        } else {
            say("Загрузки: нет доступа к файлам (кнопка «Права и ADB-команды»)")
        }
        say(Care.speedUpUi(this))
        say(Care.fixTime(this))
        say(Care.timeReport())
        say(Care.netReport(this))
        say(Care.auditText(this))
        say("✔ Готово. Неиспользуемые приложения и кэш других программ смотрите отдельными кнопками: там нужно ваше подтверждение.")
    }

    private fun cleanOld() = bg {
        say("Кэш этого приложения: освобождено ${Care.fmt(Care.clearOwnCache(this))}")
        if (Care.hasFileAccess(this)) {
            val f = Care.deleteFiles(Care.oldDownloads(Care.WEEK_MS))
            say("Загрузки старше 7 дней: освобождено ${Care.fmt(f)}")
        } else {
            runOnUiThread { askFileAccess() }
        }
    }

    private fun cleanDownloads(onlyOld: Boolean) {
        if (!Care.hasFileAccess(this)) {
            askFileAccess()
            return
        }
        val files = if (onlyOld) Care.oldDownloads(Care.WEEK_MS) else Care.allDownloads()
        if (files.isEmpty()) {
            say("Загрузки: удалять нечего")
            return
        }
        val size = files.sumOf { Care.sizeOf(it) }
        AlertDialog.Builder(this)
            .setTitle("Удалить файлы из «Загрузок»?")
            .setMessage("${files.size} шт., ${Care.fmt(size)}. Это необратимо.")
            .setPositiveButton("Удалить") { _, _ ->
                bg { say("Загрузки: освобождено ${Care.fmt(Care.deleteFiles(files))}") }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun askFileAccess() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))
                )
            } catch (e: Exception) {
                say("Выдайте доступ командой: adb shell appops set $packageName MANAGE_EXTERNAL_STORAGE allow")
            }
        } else {
            requestPermissions(
                arrayOf(
                    android.Manifest.permission.WRITE_EXTERNAL_STORAGE,
                    android.Manifest.permission.READ_EXTERNAL_STORAGE
                ), 1
            )
        }
    }

    private fun showUnused() {
        if (!Care.hasUsageAccess(this)) {
            say("Нужен доступ к статистике использования.")
            try {
                startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            } catch (e: Exception) {
                say("Если экран не открылся, выполните: adb shell appops set $packageName GET_USAGE_STATS allow")
            }
            return
        }
        bg {
            val apps = Care.unusedApps(this, 7)
            runOnUiThread {
                list.removeAllViews()
                if (apps.isEmpty()) say("Неиспользуемых приложений (7+ дней) нет")
                else say("Найдено приложений: ${apps.size}. Нажмите «Удалить», система спросит подтверждение.")
                for (a in apps) {
                    val days = if (a.lastUsed == 0L) "давно" else "${(System.currentTimeMillis() - a.lastUsed) / Care.DAY_MS} дн."
                    addRow("Удалить: ${a.label} ($days)", a.pkg, true)
                }
            }
        }
    }

    private fun showCacheHogs() {
        if (!Care.hasUsageAccess(this)) {
            say("Для размера кэша нужен доступ к статистике использования.")
            try {
                startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            } catch (e: Exception) {
                say("Если экран не открылся, выполните: adb shell appops set $packageName GET_USAGE_STATS allow")
            }
            return
        }
        bg {
            val rows = Care.cacheHogs(this, 10)
            runOnUiThread {
                list.removeAllViews()
                if (rows.isEmpty()) say("Данных о кэше нет")
                else say("Откройте приложение и нажмите «Очистить кэш» (система не позволяет делать это из другой программы).")
                for (r in rows) addRow("${r.label}: кэш ${Care.fmt(r.bytes)}", r.pkg, false)
            }
        }
    }

    private fun addRow(text: String, pkg: String, uninstall: Boolean) {
        val b = Button(this)
        b.text = text
        b.isAllCaps = false
        b.textSize = 18f
        b.setOnClickListener {
            try {
                if (uninstall) startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkg")))
                else startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg")))
            } catch (e: Exception) {
                say("Не удалось открыть экран: ${e.message}")
            }
        }
        list.addView(b)
    }

    private fun fixTime() = bg {
        say(Care.fixTime(this))
        say(Care.timeReport())
    }

    private fun setDns(host: String?) {
        if (!Care.canWriteSecure(this)) {
            say("Нужно разрешение WRITE_SECURE_SETTINGS (кнопка «Права и ADB-команды»)")
            return
        }
        try {
            val cr = contentResolver
            if (host == null) {
                Settings.Global.putString(cr, "private_dns_mode", "opportunistic")
                say("DNS: автоматический режим")
            } else {
                Settings.Global.putString(cr, "private_dns_specifier", host)
                Settings.Global.putString(cr, "private_dns_mode", "hostname")
                say("DNS: $host. Если пропал интернет, нажмите «DNS: вернуть авто».")
            }
        } catch (e: Exception) {
            say("Не удалось изменить DNS: ${e.message}")
        }
    }

    private fun openPlay() {
        val pm = packageManager
        val i = pm.getLeanbackLaunchIntentForPackage("com.android.vending")
            ?: pm.getLaunchIntentForPackage("com.android.vending")
        if (i != null) startActivity(i)
        else say("Google Play не найден. На Fire TV обновления в Appstore.")
    }

    private fun openSettings(action: String) {
        try {
            startActivity(Intent(action))
        } catch (e: Exception) {
            say("Этот экран на вашем ТВ недоступен: откройте Настройки → Система → Дата и время")
        }
    }

    private fun toggleWeekly() {
        val p = getSharedPreferences("tv", Context.MODE_PRIVATE)
        val on = !p.getBoolean("weekly", false)
        p.edit().putBoolean("weekly", on).apply()
        val wm = WorkManager.getInstance(this)
        if (on) {
            wm.enqueueUniquePeriodicWork(
                "weekly", ExistingPeriodicWorkPolicy.UPDATE,
                PeriodicWorkRequestBuilder<WeeklyWorker>(7, TimeUnit.DAYS).build()
            )
            say("Автоочистка раз в неделю: ВКЛ (свой кэш + загрузки старше 7 дней)")
        } else {
            wm.cancelUniqueWork("weekly")
            say("Автоочистка: ВЫКЛ")
        }
    }

    private fun showAdb() {
        say(
            "Один раз выдайте права с компьютера (на ТВ включите отладку по сети: Настройки → Об устройстве → 7 раз на «Сборка», затем Для разработчиков → Отладка).\n" +
                "adb connect IP_ТВ:5555\n" +
                "adb shell pm grant $packageName android.permission.WRITE_SECURE_SETTINGS\n" +
                "adb shell appops set $packageName GET_USAGE_STATS allow\n" +
                "adb shell appops set $packageName MANAGE_EXTERNAL_STORAGE allow\n" +
                "Опционально, очистка кэша всех приложений сразу (если ТВ поддерживает):\n" +
                "adb shell pm trim-caches 999G"
        )
    }
}
