package com.onime.tvcare

import android.content.Context
import androidx.work.Worker
import androidx.work.WorkerParameters

/** Раз в неделю: чистит свой кэш и удаляет из «Загрузок» файлы старше 7 дней. */
class WeeklyWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        Care.clearOwnCache(applicationContext)
        if (Care.hasFileAccess(applicationContext)) {
            Care.deleteFiles(Care.oldDownloads(Care.WEEK_MS))
        }
        return Result.success()
    }
}
