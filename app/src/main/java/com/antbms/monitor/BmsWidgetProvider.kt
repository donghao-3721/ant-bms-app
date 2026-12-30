package com.antbms.monitor

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews

class BmsWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        for (id in appWidgetIds) {
            updateOne(context, appWidgetManager, id)
        }
    }

    companion object {
        private const val PREF_NAME = "ant_bms_widget"

        fun saveAndRefresh(
            context: Context,
            soc: String,
            vip: String,
            mos: String,
            meta: String
        ) {
            context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString("soc", soc)
                .putString("vip", vip)
                .putString("mos", mos)
                .putString("meta", meta)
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
            views.setTextViewText(R.id.w_vip, sp.getString("vip", "--V  --A  --W"))
            views.setTextViewText(R.id.w_mos, sp.getString("mos", "充:--  放:--  均衡:--"))
            views.setTextViewText(R.id.w_meta, sp.getString("meta", "点击打开 ANT BMS"))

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
