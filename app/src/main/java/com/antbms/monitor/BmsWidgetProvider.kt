package com.antbms.monitor

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.util.Log
import android.widget.RemoteViews
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class BmsWidgetProvider : AppWidgetProvider() {
    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val act = intent.action
        if (act == Intent.ACTION_BOOT_COMPLETED || act == Intent.ACTION_MY_PACKAGE_REPLACED) {
            BleGatewayService.syncServiceState(context.applicationContext)
        }
        if (act == ACTION_REFRESH ||
            act == Intent.ACTION_BOOT_COMPLETED ||
            act == Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            Log.i("AntBmsBg", "onReceive action=$act")
            scheduleNext(context)
            val pending = goAsync()
            fetchOnceInBackground(context.applicationContext, pending)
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
        private val fetching = AtomicBoolean(false)

        fun getRefreshMinutes(context: Context): Int =
            context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getInt("refresh_min", 10).coerceIn(1, 120)

        fun getWidgetStyle(context: Context): String =
            context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getString("style", "classic") ?: "classic"

        fun canScheduleExact(context: Context): Boolean {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                am.canScheduleExactAlarms()
            } else true
        }

        fun getBgStatusSummary(context: Context): String {
            val sp = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            val fmt = SimpleDateFormat("HH:mm", Locale.CHINA)
            val okMs = sp.getLong("last_bg_ok_ms", 0L)
            val tryMs = sp.getLong("last_bg_attempt_ms", 0L)
            val nextMs = sp.getLong("next_bg_ms", 0L)
            val err = sp.getString("last_bg_err", "") ?: ""
            val parts = mutableListOf<String>()
            if (okMs > 0L) {
                parts.add("上次成功 ${fmt.format(Date(okMs))}")
                if (tryMs > okMs + 60_000L) {
                    parts.add("最近尝试 ${fmt.format(Date(tryMs))}")
                }
            } else if (tryMs > 0L) {
                parts.add("上次尝试 ${fmt.format(Date(tryMs))}")
            } else {
                parts.add("尚未执行后台刷新")
            }
            if (err.isNotBlank() && tryMs >= okMs) {
                parts.add("($err)")
            }
            if (nextMs > 0L) {
                parts.add("下次 ${fmt.format(Date(nextMs))}")
            }
            return parts.joinToString(" · ")
        }

        fun saveWidgetSettings(context: Context, refreshMin: Int, style: String) {
            val safeMin = refreshMin.coerceIn(1, 120)
            val safeStyle = if (style in listOf("classic", "light", "emerald", "orange")) style else "classic"
            context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putInt("refresh_min", safeMin)
                .putString("style", safeStyle)
                .apply()
            scheduleNext(context, forceJob = true)
            refreshAll(context)
            BmsStatusWidgetProvider.refreshAll(context)
        }

        fun ensureAlarmScheduled(context: Context) {
            val nextMs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getLong("next_bg_ms", 0L)
            if (nextMs <= System.currentTimeMillis() + 5_000L) {
                scheduleNext(context, touchJob = false)
            }
        }

        fun scheduleNext(context: Context, touchJob: Boolean = true, forceJob: Boolean = false) {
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
            context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit().putLong("next_bg_ms", triggerAt).apply()
            if (touchJob) {
                BmsRefreshJobService.scheduleWatchdog(context, forceReschedule = forceJob)
            }
            Log.i("AntBmsBg", "scheduleNext in ${intervalMs / 60000}m exact=${canScheduleExact(context)}")
            try {
                when {
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && am.canScheduleExactAlarms() -> {
                        am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                    }
                    Build.VERSION.SDK_INT in Build.VERSION_CODES.M..Build.VERSION_CODES.R -> {
                        am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                    }
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.M -> {
                        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                    }
                    else -> {
                        am.set(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                    }
                }
            } catch (_: Exception) {
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                    }
                } catch (_: Exception) {}
            }
        }

        fun fetchOnceInBackground(
            context: Context,
            pending: BroadcastReceiver.PendingResult? = null,
            onComplete: (() -> Unit)? = null
        ) {
            val finishAll = {
                try { pending?.finish() } catch (_: Exception) {}
                try { onComplete?.invoke() } catch (_: Exception) {}
            }
            if (BleGatewayService.isServiceRunning) {
                finishAll()
                return
            }
            val cfg = BmsAlertHelper.loadMqttConfig(context)
            if (cfg.host.isBlank() || cfg.clientId.isBlank()) {
                finishAll()
                return
            }
            if (!fetching.compareAndSet(false, true)) {
                finishAll()
                return
            }
            val sp = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            sp.edit().putLong("last_bg_attempt_ms", System.currentTimeMillis()).apply()

            Thread {
                val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "antbms:widget_refresh").apply {
                    setReferenceCounted(false)
                }
                val gotOne = AtomicBoolean(false)
                val lastStatus = AtomicReference("")
                // goAsync() 上限约 10 秒，使用 3.5s 连接超时 + 7.5s 总等待确保绝不触发广播超时被杀
                lateinit var client: MqttTcpClient
                client = MqttTcpClient(
                    onStatus = { ok, msg ->
                        lastStatus.set(msg)
                        Log.i("AntBmsBg", "mqtt status ok=$ok msg=$msg")
                    },
                    onMessage = { _, payload ->
                        if (!gotOne.get()) {
                            val ok = BmsAlertHelper.handleTelemetry(context, payload)
                            if (ok && gotOne.compareAndSet(false, true)) {
                                Log.i("AntBmsBg", "telemetry updated widgets OK")
                                client.stop()
                            }
                        }
                    },
                    connectTimeoutMs = 3500,
                    readTimeoutMs = 2000
                )
                try {
                    wl.acquire(10_000L)
                    client.start(cfg)
                    // 最多等待 7.5 秒收取一帧有效 BMS 遥测（跳过 pwhist 等非遥测包），收到立即断开省电
                    var waited = 0
                    while (!gotOne.get() && waited < 7_500) {
                        Thread.sleep(200)
                        waited += 200
                    }
                    if (gotOne.get()) {
                        sp.edit()
                            .putLong("last_bg_ok_ms", System.currentTimeMillis())
                            .putString("last_bg_err", "")
                            .apply()
                    } else {
                        val st = lastStatus.get()
                        val reason = if (st.isNotBlank()) st else "等待数据超时"
                        Log.w("AntBmsBg", "bg fetch failed: $reason")
                        sp.edit().putString("last_bg_err", reason).apply()
                    }
                } catch (e: Exception) {
                    sp.edit().putString("last_bg_err", e.message ?: "后台异常").apply()
                } finally {
                    try { client.stop() } catch (_: Exception) {}
                    try { if (wl.isHeld) wl.release() } catch (_: Exception) {}
                    fetching.set(false)
                    finishAll()
                }
            }.apply { isDaemon = false; start() }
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
