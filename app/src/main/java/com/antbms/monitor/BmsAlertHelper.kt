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

data class AlertConfig(
    val lowEnabled: Boolean = true,
    val lowSoc: Int = 20,
    val highEnabled: Boolean = true,
    val highSoc: Int = 90
)

object BmsAlertHelper {
    private const val CHANNEL_ID = "ant_bms_alert_v2"
    private const val NOTIF_LOW_ID = 1001
    private const val NOTIF_HIGH_ID = 1002
    private const val PREF_ALERT = "ant_bms_alert"

    fun loadMqttConfig(context: Context): MqttConfig {
        val prefs = context.getSharedPreferences("ant_bms_mqtt", Context.MODE_PRIVATE)
        val savedCid = prefs.getString("clientId", "") ?: ""
        return MqttConfig(
            host = prefs.getString("host", "mqtt.bemfa.com") ?: "mqtt.bemfa.com",
            port = prefs.getInt("port", 9501),
            clientId = savedCid.ifBlank { DEFAULT_BEMFA_CLIENT_ID },
            username = prefs.getString("username", "") ?: "",
            password = prefs.getString("password", "") ?: "",
            subTopic = prefs.getString("subTopic", "bms") ?: "bms",
            ctrlTopic = prefs.getString("ctrlTopic", "bmsctrl") ?: "bmsctrl",
            useTls = prefs.getBoolean("useTls", false)
        )
    }

    const val DEFAULT_BEMFA_CLIENT_ID = "80ee60284f9b46d8b85a02f5d724c6c2"

    fun loadAlertConfig(context: Context): AlertConfig {
        val sp = context.getSharedPreferences(PREF_ALERT, Context.MODE_PRIVATE)
        return AlertConfig(
            lowEnabled = sp.getBoolean("low_en", true),
            lowSoc = sp.getInt("low_soc", 20),
            highEnabled = sp.getBoolean("high_en", true),
            highSoc = sp.getInt("high_soc", 90)
        )
    }

    fun saveAlertConfig(context: Context, jsonStr: String): Boolean {
        return try {
            val o = JSONObject(jsonStr)
            val lowSoc = o.optInt("lowSoc", 20).coerceIn(1, 99)
            val highSoc = o.optInt("highSoc", 90).coerceIn(2, 100)
            context.getSharedPreferences(PREF_ALERT, Context.MODE_PRIVATE).edit()
                .putBoolean("low_en", o.optBoolean("lowEnabled", true))
                .putInt("low_soc", lowSoc)
                .putBoolean("high_en", o.optBoolean("highEnabled", true))
                .putInt("high_soc", highSoc)
                // 保存新阈值时重置触发锁定，方便立即重新生效/测试
                .putBoolean("low_notified", false)
                .putBoolean("high_notified", false)
                .putLong("last_low_ms", 0L)
                .putLong("last_high_ms", 0L)
                .apply()
            true
        } catch (_: Exception) {
            false
        }
    }

    fun handleTelemetry(context: Context, payload: String): Boolean {
        return try {
            val o = JSONObject(payload)
            if (o.optString("type") == "pwhist") return false
            val socVal = o.optDouble("soc", -1.0)
            if (socVal < 0) return false
            val socInt = Math.round(socVal).toInt()
            val v = o.optDouble("v", 0.0)
            val i = o.optDouble("i", 0.0)
            val stateText = when {
                i < -0.1 -> "充电中"
                i > 0.1  -> "放电中"
                else     -> "静置中"
            }
            val absW = Math.abs(v * i)
            val currText = if (absW >= 1000.0) {
                String.format(Locale.US, "%.1fkW", absW / 1000.0)
            } else {
                String.format(Locale.US, "%.0fW", absW)
            }
            val stateColor = when {
                i < -0.1 -> 0xFF4ADE80.toInt() // 绿色
                i > 0.1  -> 0xFFFBBF24.toInt() // 橙黄
                else     -> 0xFFE2E8F0.toInt() // 浅白
            }

            BmsWidgetProvider.saveAndRefresh(
                context.applicationContext,
                "${socInt}%",
                stateText,
                currText,
                stateColor
            )
            BmsStatusWidgetProvider.saveAndRefresh(
                context.applicationContext,
                socInt, i, v
            )

            checkBatteryAlerts(context.applicationContext, socInt, v, i)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun checkBatteryAlerts(context: Context, soc: Int, voltage: Double, current: Double) {
        val cfg = loadAlertConfig(context)
        val sp = context.getSharedPreferences(PREF_ALERT, Context.MODE_PRIVATE)

        // 放电/静置低电量提醒：低于阈值只提醒一次；除非电量增加 10% 以上 (soc >= lowSoc + 10) 后再次降到阈值才重新提醒
        if (cfg.lowEnabled) {
            val lowNotified = sp.getBoolean("low_notified", false)
            if (lowNotified) {
                if (soc >= cfg.lowSoc + 10) {
                    sp.edit().putBoolean("low_notified", false).apply()
                }
            } else if (soc <= cfg.lowSoc && current >= -0.1) {
                sp.edit()
                    .putBoolean("low_notified", true)
                    .putLong("last_low_ms", System.currentTimeMillis())
                    .apply()
                showNotification(
                    context, NOTIF_LOW_ID,
                    "ANT BMS 低电量提醒：${soc}%",
                    String.format(Locale.US, "当前总电压 %.2fV，已低于设定值 %d%%，请及时充电！", voltage, cfg.lowSoc)
                )
            }
        }

        // 充电高电量提醒：达到阈值后只提醒一次（避免重复弹窗；回落超过 10% 后才会为下一轮充电复位）
        if (cfg.highEnabled) {
            val highNotified = sp.getBoolean("high_notified", false)
            if (highNotified) {
                if (soc <= cfg.highSoc - 10) {
                    sp.edit().putBoolean("high_notified", false).apply()
                }
            } else if (soc >= cfg.highSoc && current < -0.1) {
                sp.edit()
                    .putBoolean("high_notified", true)
                    .putLong("last_high_ms", System.currentTimeMillis())
                    .apply()
                showNotification(
                    context, NOTIF_HIGH_ID,
                    "ANT BMS 充电提醒：${soc}%",
                    String.format(Locale.US, "当前总电压 %.2fV，充电电量已达设定值 %d%%！", voltage, cfg.highSoc)
                )
            }
        }
    }

    private fun showNotification(context: Context, id: Int, title: String, content: String) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "电量告警通知",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "充/放电电量达到设定阈值时推送提醒"
                enableVibration(true)
            }
            nm.createNotificationChannel(ch)
        }

        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            context, id, intent,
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
            .setContentTitle(title)
            .setContentText(content)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()

        nm.notify(id, notif)
    }
}
