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
        private const val INTERVAL_MS = 10L * 60L * 1000L // 每 10 分钟后台拉取一次

        fun scheduleNext(context: Context) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(context, BmsWidgetProvider::class.java).apply {
                action = ACTION_REFRESH
            }
            val pi = PendingIntent.getBroadcast(
                context, 2001, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val triggerAt = System.currentTimeMillis() + INTERVAL_MS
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
            val views = RemoteViews(context.packageName, R.layout.bms_widget)
            views.setTextViewText(R.id.w_soc, sp.getString("soc", "--%"))
            views.setTextViewText(R.id.w_state, sp.getString("state", "静置中"))
            views.setTextViewText(R.id.w_curr, sp.getString("curr", "0.0A"))
            views.setTextColor(R.id.w_state, sp.getInt("stateColor", 0xFFE2E8F0.toInt()))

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
