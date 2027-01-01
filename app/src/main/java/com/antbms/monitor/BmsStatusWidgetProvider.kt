package com.antbms.monitor

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.widget.RemoteViews
import java.util.Locale

class BmsStatusWidgetProvider : AppWidgetProvider() {
    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        BmsWidgetProvider.scheduleNext(context)
        BmsWidgetProvider.fetchOnceInBackground(context.applicationContext)
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        for (id in appWidgetIds) {
            updateOne(context, appWidgetManager, id)
        }
        BmsWidgetProvider.scheduleNext(context)
        BmsWidgetProvider.fetchOnceInBackground(context.applicationContext)
    }

    companion object {
        private const val PREF_STATUS = "ant_bms_status_widget"

        fun saveAndRefresh(context: Context, soc: Int, currentA: Double, voltageV: Double) {
            context.getSharedPreferences(PREF_STATUS, Context.MODE_PRIVATE)
                .edit()
                .putInt("soc", soc.coerceIn(0, 100))
                .putFloat("curr", currentA.toFloat())
                .putFloat("volt", voltageV.toFloat())
                .apply()
            refreshAll(context)
        }

        fun refreshAll(context: Context) {
            val mgr = AppWidgetManager.getInstance(context)
            val ids = mgr.getAppWidgetIds(ComponentName(context, BmsStatusWidgetProvider::class.java))
            for (id in ids) {
                updateOne(context, mgr, id)
            }
        }

        private fun updateOne(context: Context, mgr: AppWidgetManager, id: Int) {
            val sp = context.getSharedPreferences(PREF_STATUS, Context.MODE_PRIVATE)
            val soc = sp.getInt("soc", 0)
            val curr = sp.getFloat("curr", 0f).toDouble()
            val volt = sp.getFloat("volt", 0f).toDouble()
            val style = BmsWidgetProvider.getWidgetStyle(context)

            val bmp = renderBitmap(soc, curr, volt, style)
            val views = RemoteViews(context.packageName, R.layout.bms_status_widget)
            views.setImageViewBitmap(R.id.status_widget_img, bmp)

            val intent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pi = PendingIntent.getActivity(
                context, 101, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.status_widget_root, pi)
            mgr.updateAppWidget(id, views)
        }

        private fun renderBitmap(soc: Int, curr: Double, volt: Double, style: String): Bitmap {
            val w = 600
            val h = 240
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val p = Paint(Paint.ANTI_ALIAS_FLAG)

            // 背景与主题色（同步「桌面卡片设置」样式）
            val pal = when (style) {
                "light"   -> intArrayOf(0xFFFFFFFF.toInt(), 0xFFF8FAFC.toInt(), 0xFFCBD5E1.toInt(), 0xFF0F172A.toInt(), 0xFF64748B.toInt(), 0xFFE2E8F0.toInt())
                "emerald" -> intArrayOf(0xFF065F46.toInt(), 0xFF10B981.toInt(), 0xFF34D399.toInt(), 0xFFFFFFFF.toInt(), 0xFFD1FAE5.toInt(), 0x44FFFFFF)
                "orange"  -> intArrayOf(0xFF1C1917.toInt(), 0xFF451A03.toInt(), 0xFFF59E0B.toInt(), 0xFFFEF3C7.toInt(), 0xFFFCD34D.toInt(), 0xFF44403C.toInt())
                else      -> intArrayOf(0xFF0F172A.toInt(), 0xFF1E293B.toInt(), 0xFF334155.toInt(), 0xFFF8FAFC.toInt(), 0xFF94A3B8.toInt(), 0xFF334155.toInt())
            }
            val bg1 = pal[0]
            val bg2 = pal[1]
            val strokeCol = pal[2]
            val txtMain = pal[3]
            val txtSub = pal[4]
            val trackCol = pal[5]

            val bgRect = RectF(4f, 4f, w - 4f, h - 4f)
            p.shader = LinearGradient(0f, 0f, w.toFloat(), h.toFloat(), bg1, bg2, Shader.TileMode.CLAMP)
            c.drawRoundRect(bgRect, 44f, 44f, p)
            p.shader = null
            p.style = Paint.Style.STROKE
            p.strokeWidth = 3f
            p.color = strokeCol
            c.drawRoundRect(bgRect, 44f, 44f, p)

            // 中间分割线
            p.strokeWidth = 2f
            p.color = if (style == "light") 0xFFE2E8F0.toInt() else 0x33FFFFFF
            c.drawLine(w / 2f, 36f, w / 2f, h - 36f, p)

            // ===== 左半部分：充放电功率环形仪表盘 (0~100% 对应 0~5.0 kW) =====
            val absW = Math.abs(volt * curr)
            val pct = ((absW / 5000.0) * 100.0).toInt().coerceIn(0, 100)
            val isChg = curr < -0.1
            val isDsg = curr > 0.1
            val gaugeCol = when {
                isChg -> if (style == "emerald") 0xFFFFFFFF.toInt() else 0xFF22C55E.toInt()
                isDsg -> 0xFFF59E0B.toInt()
                else  -> 0xFF64748B.toInt()
            }

            val cx = 152f
            val cy = 120f
            val r = 74f
            val oval = RectF(cx - r, cy - r, cx + r, cy + r)

            p.style = Paint.Style.STROKE
            p.strokeWidth = 18f
            p.strokeCap = Paint.Cap.ROUND
            p.color = trackCol
            c.drawArc(oval, 135f, 270f, false, p)

            if (pct > 0) {
                p.color = gaugeCol
                c.drawArc(oval, 135f, 270f * (pct / 100f), false, p)
            }

            p.style = Paint.Style.FILL
            p.textAlign = Paint.Align.CENTER
            p.typeface = Typeface.DEFAULT_BOLD
            p.color = if (isChg || isDsg) gaugeCol else txtMain
            p.textSize = 42f
            c.drawText("${pct}%", cx, cy + 12f, p)

            val pwTxt = if (absW >= 1000.0) String.format(Locale.US, "%.1fkW", absW / 1000.0)
                        else String.format(Locale.US, "%.0fW", absW)
            val stTxt = when { isChg -> "充 $pwTxt"; isDsg -> "放 $pwTxt"; else -> "静置" }
            p.textSize = 24f
            p.color = txtSub
            c.drawText(stTxt, cx, cy + 54f, p)

            // ===== 右半部分：SOC 电池示意图标 =====
            val bx = 370f
            val by = 64f
            val bw = 132f
            val bh = 78f
            val batColor = when {
                soc <= 20 -> 0xFFEF4444.toInt()
                soc <= 40 -> 0xFFF59E0B.toInt()
                style == "emerald" -> 0xFFFFFFFF.toInt()
                else -> 0xFF22C55E.toInt()
            }

            // 电池外框
            p.style = Paint.Style.STROKE
            p.strokeWidth = 8f
            p.color = txtMain
            c.drawRoundRect(RectF(bx, by, bx + bw, by + bh), 16f, 16f, p)

            // 电池正极帽
            p.style = Paint.Style.FILL
            p.color = txtMain
            c.drawRoundRect(RectF(bx + bw + 4f, by + 22f, bx + bw + 18f, by + bh - 22f), 5f, 5f, p)

            // 内部电量填充条
            val pad = 11f
            val innerW = (bw - pad * 2) * (soc.coerceIn(0, 100) / 100f)
            if (innerW > 2f) {
                p.color = batColor
                c.drawRoundRect(RectF(bx + pad, by + pad, bx + pad + innerW, by + bh - pad), 8f, 8f, p)
            }

            // 电池下方大字 SOC%
            p.textAlign = Paint.Align.CENTER
            p.typeface = Typeface.DEFAULT_BOLD
            p.color = batColor
            p.textSize = 44f
            c.drawText("${soc}%", bx + bw / 2f + 6f, by + bh + 52f, p)

            return bmp
        }
    }
}
