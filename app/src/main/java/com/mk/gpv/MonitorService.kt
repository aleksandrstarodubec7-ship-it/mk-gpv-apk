package com.mk.gpv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Calendar
import java.util.concurrent.Executors

class MonitorService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private var wakeLock: PowerManager.WakeLock? = null

    companion object {
        const val CHANNEL_MONITOR = "gpv_monitor_silent_channel"
        const val MONITOR_NOTIF_ID = 7001
        const val API_BASE = "https://oblenergoniko.aleksandrstarodubec7.workers.dev"
        const val CHECK_INTERVAL_MS = 60_000L
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            executor.execute {
                try {
                    checkUpdatesInBackground()
                } catch (_: Exception) {
                }
            }
            handler.postDelayed(this, CHECK_INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannels()
        acquireWakeLock()
        startForeground(MONITOR_NOTIF_ID, buildForegroundNotification())
        handler.post(tickRunnable)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(tickRunnable)
        releaseWakeLock()
        executor.shutdownNow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mk_gpv:monitor_lock").apply {
                acquire(24 * 60 * 60 * 1000L)
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val silent = NotificationChannel(
                CHANNEL_MONITOR,
                "Фоновий моніторинг ГПВ",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = "Підтримує щохвилинну перевірку графіка відключень"
                setShowBadge(false)
            }
            nm.createNotificationChannel(silent)

            val alerts = NotificationChannel(
                MainActivity.CHANNEL_ALERTS,
                "Сповіщення ГПВ Миколаїв",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Зміни графіка, аварійні та заплановані відключення"
                enableVibration(true)
            }
            nm.createNotificationChannel(alerts)
        }
    }

    private fun buildForegroundNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pending = PendingIntent.getActivity(
            this,
            10,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_MONITOR)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("ГПВ Миколаїв • Моніторинг активний")
            .setContentText("Перевірка змін графіка та аварій щохвилини")
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setContentIntent(pending)
            .build()
    }

    private fun isQuietTime(cfg: JSONObject): Boolean {
        if (!cfg.optBoolean("quietEnabled", true)) return false
        val startStr = cfg.optString("quietStart", "22:00")
        val endStr = cfg.optString("quietEnd", "08:00")
        val sParts = startStr.split(":")
        val eParts = endStr.split(":")
        if (sParts.size < 2 || eParts.size < 2) return false
        val startMins = (sParts[0].toIntOrNull() ?: 22) * 60 + (sParts[1].toIntOrNull() ?: 0)
        val endMins = (eParts[0].toIntOrNull() ?: 8) * 60 + (eParts[1].toIntOrNull() ?: 0)

        val cal = Calendar.getInstance()
        val curMins = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        return when {
            startMins == endMins -> true
            startMins < endMins -> curMins in startMins until endMins
            else -> curMins >= startMins || curMins < endMins
        }
    }

    private fun fetchJson(urlStr: String): JSONObject? {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 12000
            readTimeout = 12000
            requestMethod = "GET"
            setRequestProperty("Cache-Control", "no-cache")
        }
        return try {
            if (conn.responseCode == 200) {
                val text = conn.inputStream.bufferedReader().use { it.readText() }
                JSONObject(text)
            } else null
        } finally {
            conn.disconnect()
        }
    }

    private fun checkUpdatesInBackground() {
        val prefs = getSharedPreferences("gpv_prefs", Context.MODE_PRIVATE)
        val cfgRaw = prefs.getString("monitor_config", null) ?: return
        val cfg = JSONObject(cfgRaw)
        if (!cfg.optBoolean("autoRefresh", true)) return

        val queue = cfg.optString("queue", "4.1").ifBlank { "4.1" }
        val domId = cfg.optString("domId", "")
        val branchId = cfg.optString("branchId", "")
        val quietNow = isQuietTime(cfg)

        val schedUrl = "$API_BASE/schedule?queue=${URLEncoder.encode(queue, "UTF-8")}&include_tomorrow=1&_=${System.currentTimeMillis()}"
        val schedJson = fetchJson(schedUrl)
        if (schedJson != null) {
            val todayObj = schedJson.optJSONObject("today")
            val slotsArr = todayObj?.optJSONArray(queue)
            if (slotsArr != null && slotsArr.length() > 0) {
                val sigToday = slotsArr.toString()
                val prevSigKey = "last_today_sig_$queue"
                val prevSig = prefs.getString(prevSigKey, null)
                if (prevSig != null && prevSig != sigToday && !quietNow) {
                    sendPush(
                        "Зміна по вашій підгрупі",
                        "Оновлено графік відключень для підчерги $queue",
                        2001
                    )
                }
                prefs.edit().putString(prevSigKey, sigToday).apply()
            }

            val tomorrowObj = schedJson.optJSONObject("tomorrow")
                ?: schedJson.optJSONObject("nextDay")
                ?: schedJson.optJSONObject("tomorrowSchedule")
            val tomorrowArr = tomorrowObj?.optJSONArray(queue)
                ?: schedJson.optJSONArray("tomorrow")
            if (tomorrowArr != null && tomorrowArr.length() > 0) {
                val tmSig = tomorrowArr.toString()
                val prevTmKey = "last_tomorrow_sig_$queue"
                val prevTm = prefs.getString(prevTmKey, null)
                if (prevTm != tmSig) {
                    prefs.edit().putString(prevTmKey, tmSig).apply()
                    if (!quietNow) {
                        sendPush(
                            "Додано графік на завтра",
                            "Оприлюднено графік відключень на завтра для підчерги $queue",
                            2002
                        )
                    }
                }
            }
        }

        val worksParams = mutableListOf<String>()
        if (domId.isNotBlank()) worksParams.add("house_id=${URLEncoder.encode(domId, "UTF-8")}")
        if (branchId.isNotBlank()) worksParams.add("branch=${URLEncoder.encode(branchId, "UTF-8")}")
        worksParams.add("_=${System.currentTimeMillis()}")

        val worksJson = fetchJson("$API_BASE/works?${worksParams.joinToString("&")}")
        val items: JSONArray? = worksJson?.optJSONArray("items")
        if (items != null) {
            for (i in 0 until items.length()) {
                val w = items.optJSONObject(i) ?: continue
                val reason = w.optString("reason", "")
                if (reason.lowercase().contains("графік погодинних") || reason.lowercase().contains("гпв")) {
                    continue
                }
                val combined = "${w.optString("workType")} ${w.optString("rawType")} $reason".lowercase()
                val isEmergency = combined.contains("авар") || combined.contains("avari") || combined.contains("emerg") || combined.contains("пошкодж")
                val title = if (isEmergency) "додано АВАРІЙНІ відключення" else "додано ЗАПЛАНОВАНІ відключення"
                val fp = "work_${domId}_${queue}_${w.optString("id")}_${title}_${w.optString("startAt")}"

                if (!prefs.getBoolean(fp, false)) {
                    prefs.edit().putBoolean(fp, true).apply()
                    if (!quietNow) {
                        sendPush(
                            title,
                            reason.ifBlank { "Зафіксовано перерву в електропостачанні за вашою адресою" },
                            3000 + i
                        )
                    }
                }
            }
        }
    }

    private fun sendPush(title: String, body: String, notifId: Int) {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            this,
            notifId,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, MainActivity.CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()

        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(notifId, notification)
    }
}
