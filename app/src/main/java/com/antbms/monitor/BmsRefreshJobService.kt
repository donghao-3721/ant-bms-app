package com.antbms.monitor

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context

/**
 * JobScheduler 兜底保活定时任务：
 * 在 vivo OriginOS 等激进冻结后台闹钟的 ROM 上，即使 AlarmManager 被冻结或清除，
 * 系统级持久化 JobScheduler 仍会周期唤醒拉取一次数据并重新挂上 AlarmManager。
 */
class BmsRefreshJobService : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        val appCtx = applicationContext
        BmsWidgetProvider.scheduleNext(appCtx)
        BmsWidgetProvider.fetchOnceInBackground(appCtx) {
            try {
                jobFinished(params, false)
            } catch (_: Exception) {}
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean = false

    companion object {
        private const val JOB_ID = 3001

        fun scheduleWatchdog(context: Context) {
            try {
                val js = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
                val minIntervalMs = 15L * 60L * 1000L // Android JobScheduler 周期下限为 15 分钟
                val userMs = BmsWidgetProvider.getRefreshMinutes(context).toLong() * 60L * 1000L
                val periodMs = if (userMs > minIntervalMs) userMs else minIntervalMs
                val info = JobInfo.Builder(
                    JOB_ID,
                    ComponentName(context, BmsRefreshJobService::class.java)
                )
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPeriodic(periodMs)
                    .setPersisted(true)
                    .build()
                js.schedule(info)
            } catch (_: Exception) {}
        }
    }
}
