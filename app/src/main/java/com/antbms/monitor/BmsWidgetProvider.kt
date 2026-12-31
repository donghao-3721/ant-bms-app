package com.antbms.monitor

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.RemoteViews
import java.util.concurrent.atomic.AtomicBoolean

class BmsWidgetProvider : AppWidgetProvider() {
    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val act = intent.action
        if (act == ACTION_REFRESH || act == Intent.ACTION_BOOT_COMPLETED) {
            scheduleNext(context)
            fetchOnceInBackground(context.applicationContext)
        }
    }

    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        scheduleNext(context)
        fetchOnceInBackground(context.applicationContext)
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        for (id in appWidgetIds) {
            updateOne(context, appWidgetManager, id)
        }
        scheduleNext(context)
        fetchOnceInBackground(context.applicationContext)
    }

    companion object {
        private const val PREF_NAME = "ant_bms_widget"
        const val ACTION_REFRESH = "com.antbms.monitor.ACTION_REFRESH"

        fun getRefreshMinutes(context: Context): Int =
            context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getInt("refresh_min", 10).coerceIn(1, 120)

        fun getWidgetStyle(context: Context): String =
            context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getString("style", "classic") ?: "classic"

        fun saveWidgetSettings(context: Context, refreshMin: Int, style: String) {
            val safeMin = refreshMin.coerceIn(1, 120)
            val safeStyle = if (style in listOf("classic", "light", "emerald", "orange")) style else "classic"
            context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putInt("refresh_min", safeMin)
                .putString("style", safeStyle)
                .apply()
            scheduleNext(context)
            refreshAll(context)
            BmsStatusWidgetProvider.refreshAll(context)
        }

        fun scheduleNext(context: Context) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(context, BmsWidgetProvider::class.java).apply {
                action = ACTION_REFRESH
            }
            val pi = PendingIntent.getBroadcast(
                context, 2001, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val intervalMs = getRefreshMinutes(context).toLong() * 60L * 1000L
            val triggerAt = System.currentTimeMillis() + intervalMs
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                } else {
                    am.set(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                }
            } catch (_: Exception) {}
        }

        private fun fetchOnceInBackground(context: Context) {
            val cfg = BmsAlertHelper.loadMqttConfig(context)
            if (cfg.host.isBlank()) return
            Thread {
                val gotOne = AtomicBoolean(false)
                lateinit var client: MqttTcpClient
                client = MqttTcpClient(
                    onStatus = { _, _ -> },
                    onMessage = { _, payload ->
                        if (gotOne.compareAndSet(false, true)) {
                            BmsAlertHelper.handleTelemetry(context, payload)
                            client.stop()
                        }
                    }
                )
                try {
                    client.start(cfg)
                    // 最多等待 12 秒收取一帧数据，收到立即断开省电
                    var waited = 0
                    while (!gotOne.get() && waited < 12_000) {
                        Thread.sleep(300)
                        waited += 300
                    }
                } catch (_: Exception) {
                } finally {
                    client.stop()
                }
            }.apply { isDaemon = true; start() }
        }

        fun saveAndRefresh(
            context: Context,
            soc: String,
            stateText: String,
            currText: String,
            stateColor: Int
        ) {
            context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString("soc", soc)
                .putString("state", stateText)
                .putString("curr", currText)
                .putInt("stateColor", stateColor)
                .apply()
            refreshAll(context)
        }

        fun refreshAll(context: Context) {
            val mgr = AppWidgetManager.getInstance(context)
            val ids = mgr.getAppWidgetIds(ComponentName(context, BmsWidgetProvider::class.java))
            for (id in ids) {
                updateOne(context, mgr, id)
            }
        }

        private fun updateOne(context: Context, mgr: AppWidgetManager, id: Int) {
            val sp = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            val style = sp.getString("style", "classic") ?: "classic"
            val views = RemoteViews(context.packageName, R.layout.bms_widget)

            val bgRes = when (style) {
                "light"   -> R.drawable.widget_bg_light
                "emerald" -> R.drawable.widget_bg_emerald
                "orange"  -> R.drawable.widget_bg_orange
                else      -> R.drawable.widget_bg
            }
            val socColor = when (style) {
                "light"   -> 0xFF15803D.toInt()
                "emerald" -> 0xFFFFFFFF.toInt()
                "orange"  -> 0xFFFBBF24.toInt()
                else      -> 0xFF4ADE80.toInt()
            }
            val currColor = when (style) {
                "light"   -> 0xFF0F172A.toInt()
                "emerald" -> 0xFFECFDF5.toInt()
                "orange"  -> 0xFFFEF3C7.toInt()
                else      -> 0xFFCBD5E1.toInt()
            }
            val rawStateColor = sp.getInt("stateColor", 0xFFE2E8F0.toInt())
            val stateColor = if (style == "light") {
                when (rawStateColor) {
                    0xFF4ADE80.toInt() -> 0xFF15803D.toInt()
                    0xFFFBBF24.toInt() -> 0xFFB45309.toInt()
                    else               -> 0xFF334155.toInt()
                }
            } else {
                rawStateColor
            }

            views.setInt(R.id.widget_root, "setBackgroundResource", bgRes)
            views.setTextViewText(R.id.w_soc, sp.getString("soc", "--%"))
            views.setTextColor(R.id.w_soc, socColor)
            views.setTextViewText(R.id.w_state, sp.getString("state", "静置中"))
            views.setTextColor(R.id.w_state, stateColor)
            views.setTextViewText(R.id.w_curr, sp.getString("curr", "0W"))
            views.setTextColor(R.id.w_curr, currColor)

            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pi = PendingIntent.getActivity(
                context, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_root, pi)
            mgr.updateAppWidget(id, views)
        }
    }
}
