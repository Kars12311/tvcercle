package com.onime.tvcare

import android.app.AlarmManager
import android.app.AppOpsManager
import android.app.usage.StorageStatsManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.Process
import android.os.storage.StorageManager
import android.provider.Settings
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

data class AppRow(val pkg: String, val label: String, val lastUsed: Long)
data class CacheRow(val pkg: String, val label: String, val bytes: Long)
data class Finding(val label: String, val reasons: List<String>)

object Care {
    const val DAY_MS = 24L * 60 * 60 * 1000
    const val WEEK_MS = 7 * DAY_MS
    const val SECURE = "android.permission.WRITE_SECURE_SETTINGS"

    fun fmt(b: Long): String = when {
        b >= (1L shl 30) -> "%.1f ГБ".format(b / 1073741824.0)
        b >= (1L shl 20) -> "%.1f МБ".format(b / 1048576.0)
        else -> "${b / 1024} КБ"
    }

    // ---------- Файлы ----------

    fun sizeOf(f: File): Long =
        if (f.isFile) f.length() else (f.listFiles()?.sumOf { sizeOf(it) } ?: 0L)

    fun clearOwnCache(ctx: Context): Long {
        var freed = 0L
        for (d in listOfNotNull(ctx.cacheDir, ctx.externalCacheDir)) {
            freed += sizeOf(d)
            d.listFiles()?.forEach { it.deleteRecursively() }
        }
        return freed
    }

    fun hasFileAccess(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else ctx.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED

    @Suppress("DEPRECATION")
    fun downloadsDir(): File =
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)

    fun allDownloads(): List<File> = downloadsDir().listFiles()?.toList() ?: emptyList()

    fun oldDownloads(olderThanMs: Long): List<File> {
        val now = System.currentTimeMillis()
        return allDownloads().filter { now - it.lastModified() >= olderThanMs }
    }

    fun deleteFiles(files: List<File>): Long {
        var freed = 0L
        for (f in files) {
            val s = sizeOf(f)
            if (f.deleteRecursively()) freed += s
        }
        return freed
    }

    // ---------- Приложения ----------

    private fun isSystem(ai: ApplicationInfo): Boolean =
        (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0 ||
            (ai.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0

    private fun homePkg(pm: PackageManager): String? {
        val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        return pm.resolveActivity(i, 0)?.activityInfo?.packageName
    }

    fun hasUsageAccess(ctx: Context): Boolean {
        val ops = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        @Suppress("DEPRECATION")
        val mode = ops.checkOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName
        )
        return mode == AppOpsManager.MODE_ALLOWED
    }

    fun unusedApps(ctx: Context, days: Int): List<AppRow> {
        val pm = ctx.packageManager
        val usm = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val now = System.currentTimeMillis()
        val stats = usm.queryUsageStats(UsageStatsManager.INTERVAL_BEST, now - 60 * DAY_MS, now)
        val last = HashMap<String, Long>()
        for (s in stats) {
            if (s.lastTimeUsed > (last[s.packageName] ?: 0L)) last[s.packageName] = s.lastTimeUsed
        }
        val limit = now - days * DAY_MS
        val home = homePkg(pm)
        val res = ArrayList<AppRow>()
        for (ai in pm.getInstalledApplications(0)) {
            if (isSystem(ai) || ai.packageName == ctx.packageName || ai.packageName == home) continue
            if (pm.getLaunchIntentForPackage(ai.packageName) == null &&
                pm.getLeanbackLaunchIntentForPackage(ai.packageName) == null
            ) continue
            val installedAt = try {
                pm.getPackageInfo(ai.packageName, 0).firstInstallTime
            } catch (e: Exception) {
                0L
            }
            if (installedAt > limit) continue
            val lu = last[ai.packageName] ?: 0L
            if (lu < limit) res.add(AppRow(ai.packageName, pm.getApplicationLabel(ai).toString(), lu))
        }
        return res.sortedBy { it.lastUsed }
    }

    fun cacheHogs(ctx: Context, top: Int): List<CacheRow> {
        val pm = ctx.packageManager
        val ssm = ctx.getSystemService(Context.STORAGE_STATS_SERVICE) as StorageStatsManager
        val res = ArrayList<CacheRow>()
        for (ai in pm.getInstalledApplications(0)) {
            try {
                val st = ssm.queryStatsForPackage(
                    StorageManager.UUID_DEFAULT, ai.packageName, Process.myUserHandle()
                )
                if (st.cacheBytes > 0) {
                    res.add(CacheRow(ai.packageName, pm.getApplicationLabel(ai).toString(), st.cacheBytes))
                }
            } catch (e: Exception) {
                // пропускаем приложения, по которым нет статистики
            }
        }
        return res.sortedByDescending { it.bytes }.take(top)
    }

    // ---------- Проверка безопасности (эвристика, не антивирус) ----------

    @Suppress("DEPRECATION")
    fun audit(ctx: Context): List<Finding> {
        val pm = ctx.packageManager
        val acc = Settings.Secure.getString(ctx.contentResolver, "enabled_accessibility_services") ?: ""
        val res = ArrayList<Finding>()
        for (pi in pm.getInstalledPackages(PackageManager.GET_PERMISSIONS)) {
            val ai = pi.applicationInfo ?: continue
            if (isSystem(ai) || pi.packageName == ctx.packageName) continue
            val perms = pi.requestedPermissions?.toSet() ?: emptySet()
            val why = ArrayList<String>()
            val installer: String? = try {
                if (Build.VERSION.SDK_INT >= 30) pm.getInstallSourceInfo(pi.packageName).installingPackageName
                else pm.getInstallerPackageName(pi.packageName)
            } catch (e: Exception) {
                null
            }
            if (installer == null) why.add("установлено вручную (APK, не из магазина)")
            if (acc.contains(pi.packageName)) why.add("включена как служба спецвозможностей")
            if ("android.permission.SYSTEM_ALERT_WINDOW" in perms) why.add("может рисовать поверх других окон")
            if ("android.permission.REQUEST_INSTALL_PACKAGES" in perms) why.add("может устанавливать другие приложения")
            if (why.isNotEmpty()) res.add(Finding(pm.getApplicationLabel(ai).toString(), why))
        }
        return res.sortedByDescending { it.reasons.size }
    }

    fun auditText(ctx: Context): String {
        val f = audit(ctx)
        if (f.isEmpty()) return "Проверка безопасности: подозрительных признаков не найдено"
        val sb = StringBuilder("Проверка безопасности (это эвристика, не антивирус). Стоит посмотреть:\n")
        for (x in f.take(12)) sb.append("• ${x.label}: ${x.reasons.joinToString("; ")}\n")
        if (f.size > 12) sb.append("…и ещё ${f.size - 12}\n")
        return sb.toString().trim()
    }

    // ---------- Настройка системы (нужен WRITE_SECURE_SETTINGS) ----------

    fun canWriteSecure(ctx: Context): Boolean =
        ctx.checkSelfPermission(SECURE) == PackageManager.PERMISSION_GRANTED

    fun speedUpUi(ctx: Context): String {
        if (!canWriteSecure(ctx)) return "Ускорение интерфейса: нет разрешения WRITE_SECURE_SETTINGS (кнопка «Права и ADB»)"
        return try {
            val cr = ctx.contentResolver
            Settings.Global.putFloat(cr, Settings.Global.WINDOW_ANIMATION_SCALE, 0.5f)
            Settings.Global.putFloat(cr, Settings.Global.TRANSITION_ANIMATION_SCALE, 0.5f)
            Settings.Global.putFloat(cr, Settings.Global.ANIMATOR_DURATION_SCALE, 0.5f)
            "Анимации системы ускорены в 2 раза"
        } catch (e: Exception) {
            "Не удалось изменить анимации: ${e.message}"
        }
    }

    fun fixTime(ctx: Context): String {
        val sb = StringBuilder()
        if (canWriteSecure(ctx)) {
            try {
                Settings.Global.putInt(ctx.contentResolver, Settings.Global.AUTO_TIME, 1)
                sb.append("Автоматическое время по сети: включено\n")
            } catch (e: Exception) {
                sb.append("Не удалось включить авто-время\n")
            }
        } else {
            sb.append("Авто-время: нет разрешения WRITE_SECURE_SETTINGS\n")
        }
        val tz = ZoneId.systemDefault().id
        if (tz != "Europe/Moscow") {
            try {
                (ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager).setTimeZone("Europe/Moscow")
                sb.append("Часовой пояс: Москва\n")
            } catch (e: Exception) {
                sb.append("Часовой пояс сейчас $tz. Выберите «Москва» в настройках даты (кнопка «Настройки даты и времени»)\n")
            }
        } else {
            sb.append("Часовой пояс: Москва, всё верно\n")
        }
        return sb.toString().trim()
    }

    // ---------- Время и сеть ----------

    private fun ntpTime(): Long? = try {
        val s = DatagramSocket()
        s.soTimeout = 4000
        val buf = ByteArray(48)
        buf[0] = 0x1B
        s.send(DatagramPacket(buf, buf.size, InetAddress.getByName("pool.ntp.org"), 123))
        s.receive(DatagramPacket(buf, buf.size))
        s.close()
        var sec = 0L
        var frac = 0L
        for (i in 40..43) sec = (sec shl 8) or (buf[i].toLong() and 0xff)
        for (i in 44..47) frac = (frac shl 8) or (buf[i].toLong() and 0xff)
        (sec - 2208988800L) * 1000 + frac * 1000 / 0x100000000L
    } catch (e: Exception) {
        null
    }

    fun timeReport(): String {
        val net = ntpTime() ?: return "Точное время получить не удалось (нет доступа к pool.ntp.org)"
        val diff = (System.currentTimeMillis() - net) / 1000
        val fmt = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss").withZone(ZoneId.of("Europe/Moscow"))
        return "Точное московское время: ${fmt.format(Instant.ofEpochMilli(net))}\n" +
            "Расхождение часов ТВ: $diff с"
    }

    @Suppress("DEPRECATION")
    fun netReport(ctx: Context): String {
        val sb = StringBuilder()
        val t0 = System.nanoTime()
        val dnsOk = try {
            InetAddress.getByName("www.google.com")
            true
        } catch (e: Exception) {
            false
        }
        val dnsMs = (System.nanoTime() - t0) / 1_000_000
        sb.append(if (dnsOk) "DNS-ответ: $dnsMs мс\n" else "DNS не ответил\n")

        try {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val ci = wm.connectionInfo
            if (ci != null && ci.frequency > 0) {
                sb.append("Wi-Fi: ${ci.frequency} МГц, скорость линка ${ci.linkSpeed} Мбит/с\n")
                if (ci.frequency < 3000) sb.append("Подсказка: сеть 2.4 ГГц, на 5 ГГц обычно быстрее и стабильнее\n")
            } else {
                sb.append("Подключение не по Wi-Fi (кабель или нет данных)\n")
            }
        } catch (e: Exception) {
            sb.append("Данные Wi-Fi недоступны\n")
        }

        try {
            val c = URL("https://speed.cloudflare.com/__down?bytes=5000000").openConnection() as HttpURLConnection
            c.connectTimeout = 6000
            c.readTimeout = 10000
            val start = System.nanoTime()
            var total = 0L
            c.inputStream.use { ins ->
                val b = ByteArray(32768)
                while (true) {
                    val n = ins.read(b)
                    if (n < 0) break
                    total += n
                }
            }
            val sec = (System.nanoTime() - start) / 1e9
            sb.append("Скорость загрузки: %.1f Мбит/с\n".format(total * 8 / 1e6 / sec))
        } catch (e: Exception) {
            sb.append("Замер скорости не удался (сервер недоступен)\n")
        }
        if (dnsOk && dnsMs > 100) sb.append("DNS медленный: попробуйте кнопку «Быстрый DNS»\n")
        return sb.toString().trim()
    }
}
