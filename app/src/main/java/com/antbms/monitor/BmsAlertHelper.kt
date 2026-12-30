package com.antbms.monitor

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object BmsAlertHelper {
    private const val CHANNEL_ID = "ant_bms_low_bat"
    private const val NOTIF_ID = 1001
    private const val PREF_ALERT = "ant_bms_alert"

    fun loadMqttConfig(context: Context): MqttConfig {
        val prefs = context.getSharedPreferences("ant_bms_mqtt", Context.MODE_PRIVATE)
        return MqttConfig(
            host = prefs.getString("host", "mqtt.bemfa.com") ?: "mqtt.bemfa.com",
            port = prefs.getInt("port", 9501),
            clientId = prefs.getString("clientId", "") ?: "",
            username = prefs.getString("username", "") ?: "",
            password = prefs.getString("password", "") ?: "",
            subTopic = prefs.getString("subTopic", "bms") ?: "bms",
            ctrlTopic = prefs.getString("ctrlTopic", "bmsctrl") ?: "bmsctrl",
            useTls = prefs.getBoolean("useTls", false)
        )
    }

    fun handleTelemetry(context: Context, payload: String) {
        try {
            val o = JSONObject(payload)
            val socVal = o.optDouble("soc", -1.0)
            if (socVal < 0) return
            val socInt = Math.round(socVal).toInt()
            val v = o.optDouble("v", 0.0)
            val i = o.optDouble("i", 0.0)
            val w = Math.round(v * i)
            val vip = String.format(Locale.US, "%.2fV  %.1fA  %dW", v, i, w)
            val cm = if (o.optInt("cm", 0) == 1) "开" else "关"
            val dm = if (o.optInt("dm", 0) == 1) "开" else "关"
            val bl = if (o.optInt("bl", 0) > 0) "开" else "关"
            val tm = o.optDouble("tm", 0.0)
            val tStr = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())

            BmsWidgetProvider.saveAndRefresh(
                context.applicationContext,
                "${socInt}%",
                vip,
                "充:$cm  放:$dm  均衡:$bl",
                String.format(Locale.US, "MOS:%.1f°C  更新:%s", tm, tStr)
            )

            checkLowBatteryAlert(context.applicationContext, socInt, v)
        } catch (_: Exception) {}
    }

    private fun checkLowBatteryAlert(context: Context, soc: Int, voltage: Double) {
        val sp = context.getSharedPreferences(PREF_ALERT, Context.MODE_PRIVATE)
        val lastAlertMs = sp.getLong("last_low_ms", 0L)
        val now = System.currentTimeMillis()
        if (soc > 22) {
            if (lastAlertMs != 0L) sp.edit().putLong("last_low_ms", 0L).apply()
            return
        }
        // SOC <= 20% 时弹出通知提示（30 分钟内不重复骚扰）
        if (soc <= 20 && (now - lastAlertMs) > 30L * 60L * 1000L) {
            sp.edit().putLong("last_low_ms", now).apply()
            showLowBatteryNotification(context, soc, voltage)
        }
    }

    private fun showLowBatteryNotification(context: Context, soc: Int, voltage: Double) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "低电量告警",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "电池 SOC 低于 20% 时弹出告警提醒"
                enableVibration(true)
            }
            nm.createNotificationChannel(ch)
        }

        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
        }

        val notif = builder
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("ANT BMS 低电量提醒：${soc}%")
            .setContentText(String.format(Locale.US, "当前总电压 %.2fV，已低于 20%%，请及时充电！", voltage))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()

        nm.notify(NOTIF_ID, notif)
    }
}
