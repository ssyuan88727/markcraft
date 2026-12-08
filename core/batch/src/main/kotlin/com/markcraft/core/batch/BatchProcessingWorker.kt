package com.markcraft.core.batch

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.markcraft.core.common.constants.BatchConstants
import com.markcraft.core.common.model.BatchJobStatus
import com.markcraft.core.common.model.BatchJobType
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * WorkManager foreground worker executing batch image jobs serially via [BatchExecutionEngine].
 *
 * Compliance (SPEC.md 3.4 & 5.2):
 * - Declares `FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING` (API 35+) / `DATA_SYNC` (API 34).
 * - Throttles progress notification updates to <= 1 per 500ms via [NotificationThrottler].
 * - Attaches PendingIntent deep link to [BatchConstants.DEEP_LINK_BATCH_PROGRESS_URI].
 * - Handles Android 15 foreground service timeout (`STOP_REASON_FOREGROUND_SERVICE_TIMEOUT`)
 *   cleanly by transitioning unfinished items to `INTERRUPTED` and cleaning staging files.
 */
@HiltWorker
class BatchProcessingWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val executionEngine: BatchExecutionEngine,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val jobId = inputData.getString(KEY_JOB_ID)
        if (jobId.isNullOrBlank()) {
            return Result.failure()
        }

        // Promote to foreground safely (continues even if POST_NOTIFICATIONS is denied on API 33+)
        runCatching {
            setForeground(
                createForegroundInfo(
                    buildNotification(
                        title = "批次處理準備中",
                        contentText = "正在初始化背景佇列…",
                        processed = 0,
                        total = 0,
                        ongoing = true,
                    ),
                ),
            )
        }

        val finalStatus = executionEngine.execute(
            jobId = jobId,
            onProgress = { progress ->
                val notification = buildProgressNotification(progress)
                if (progress.isTerminal) {
                    postTerminalNotificationSafely(notification)
                } else {
                    runCatching {
                        setForeground(createForegroundInfo(notification))
                    }
                }
            },
            isTimeoutSignal = { isForegroundTimeoutStop() },
        )

        if (finalStatus == BatchJobStatus.INTERRUPTED) {
            // Explicitly cancel this work ID after timeout/interruption so WorkManager
            // does not auto-reschedule and re-run over an already terminal INTERRUPTED job.
            withContext(NonCancellable) {
                runCatching {
                    WorkManager.getInstance(applicationContext).cancelWorkById(id)
                }
            }
        }

        return when (finalStatus) {
            BatchJobStatus.COMPLETED_ALL,
            BatchJobStatus.COMPLETED_WITH_ERRORS,
            BatchJobStatus.CANCELLED,
            BatchJobStatus.INTERRUPTED,
            -> Result.success()

            else -> Result.failure()
        }
    }

    private fun isForegroundTimeoutStop(): Boolean {
        if (!isStopped) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            stopReason == WorkInfo.STOP_REASON_FOREGROUND_SERVICE_TIMEOUT ||
                stopReason == WorkInfo.STOP_REASON_TIMEOUT
        } else {
            false
        }
    }

    private fun createForegroundInfo(notification: Notification): ForegroundInfo = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM -> ForegroundInfo(
            FOREGROUND_NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING,
        )

        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> ForegroundInfo(
            FOREGROUND_NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )

        else -> ForegroundInfo(FOREGROUND_NOTIFICATION_ID, notification)
    }

    private fun buildProgressNotification(progress: BatchProgressNotification): Notification {
        val typeLabel = when (progress.jobType) {
            BatchJobType.REMOVE -> "去浮水印"
            BatchJobType.ADD -> "上浮水印"
        }
        val (title, text) = when (progress.status) {
            BatchJobStatus.COMPLETED_ALL -> "$typeLabel 批次完成" to
                "已完成 ${progress.completedCount} / ${progress.totalCount} 張圖片"

            BatchJobStatus.COMPLETED_WITH_ERRORS -> "$typeLabel 批次完成（含失敗）" to
                "成功 ${progress.completedCount} 張，失敗 ${progress.failedCount} 張"

            BatchJobStatus.CANCELLED -> "$typeLabel 批次已取消" to
                "已保留完成的 ${progress.completedCount} 張圖片"

            BatchJobStatus.INTERRUPTED -> "$typeLabel 批次已中斷" to
                "中斷前已完成 ${progress.completedCount} 張圖片"

            BatchJobStatus.CANCELLING -> "正在取消 $typeLabel 批次…" to
                "已處理 ${progress.processedCount} / ${progress.totalCount} 張"

            else -> "正在執行 $typeLabel 批次" to
                "進度 ${progress.processedCount} / ${progress.totalCount} 張"
        }

        return buildNotification(
            title = title,
            contentText = text,
            processed = progress.processedCount,
            total = progress.totalCount,
            ongoing = !progress.isTerminal,
        )
    }

    private fun buildNotification(
        title: String,
        contentText: String,
        processed: Int,
        total: Int,
        ongoing: Boolean,
    ): Notification {
        val deepLinkIntent = Intent(
            Intent.ACTION_VIEW,
            Uri.parse(BatchConstants.DEEP_LINK_BATCH_PROGRESS_URI),
        ).apply {
            setPackage(applicationContext.packageName)
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }

        val pendingIntent = PendingIntent.getActivity(
            applicationContext,
            DEEP_LINK_REQUEST_CODE,
            deepLinkIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = NotificationCompat.Builder(
            applicationContext,
            BatchConstants.BATCH_NOTIFICATION_CHANNEL_ID,
        )
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(contentText)
            .setContentIntent(pendingIntent)
            .setOnlyAlertOnce(true)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)

        if (ongoing && total > 0) {
            builder.setProgress(total, processed.coerceIn(0, total), false)
        } else if (ongoing) {
            builder.setProgress(0, 0, true)
        }
        return builder.build()
    }

    private fun postTerminalNotificationSafely(notification: Notification) {
        runCatching {
            NotificationManagerCompat.from(applicationContext)
                .notify(TERMINAL_NOTIFICATION_ID, notification)
        }
    }

    companion object {
        const val KEY_JOB_ID: String = "job_id"
        private const val FOREGROUND_NOTIFICATION_ID: Int = 3001
        private const val TERMINAL_NOTIFICATION_ID: Int = 3002
        private const val DEEP_LINK_REQUEST_CODE: Int = 3010
    }
}
