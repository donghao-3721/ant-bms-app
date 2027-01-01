package com.antbms.monitor

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.util.Log

/**
 * JobScheduler 兜底保活定时任务：
 * 在 vivo OriginOS 等 ROM 上，即使 AlarmManager 被冻结或清除，
 * 持久化 JobScheduler 仍会周期唤醒拉取数据，并仅在闹钟已过期时重新挂上 AlarmManager。
 */
class BmsRefreshJobService : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        val appCtx = applicationContext
        Log.i("AntBmsBg", "JobService onStartJob")
        // 仅当 AlarmManager 已过期未触发时才补挂闹钟，避免把正常倒计时往后推，更绝不重排自身 Job！
        BmsWidgetProvider.ensureAlarmScheduled(appCtx)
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

        fun scheduleWatchdog(context: Context, forceReschedule: Boolean = false) {
            try {
                val js = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
                val minIntervalMs = 15L * 60L * 1000L // Android JobScheduler 周期下限为 15 分钟
                val userMs = BmsWidgetProvider.getRefreshMinutes(context).toLong() * 60L * 1000L
                val periodMs = if (userMs > minIntervalMs) userMs else minIntervalMs

                val existing = js.getPendingJob(JOB_ID)
                if (!forceReschedule && existing != null && existing.intervalMillis == periodMs) {
                    return // 已经按当前周期排好，不重复 schedule，防止死循环！
                }

                val info = JobInfo.Builder(
                    JOB_ID,
                    ComponentName(context, BmsRefreshJobService::class.java)
                )
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPeriodic(periodMs)
                    .setPersisted(true)
                    .build()
                js.schedule(info)
                Log.i("AntBmsBg", "JobScheduler watchdog scheduled periodMs=$periodMs")
            } catch (e: Exception) {
                Log.e("AntBmsBg", "scheduleWatchdog err: ${e.message}")
            }
        }
    }
}
