package com.subflow.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.subflow.R
import com.subflow.data.ResultStore
import com.subflow.models.SubtitleResult
import com.subflow.pipeline.PipelineRunner
import com.subflow.ui.MainActivity
import com.subflow.utils.FileUtils

/**
 * "subtitles ready" notification with Save/Share, posted after a background run.
 * separate from the foreground-service notification that dies when the run ends.
 */
object ResultNotifier {

    const val NOTIF_ID = 43
    private const val CHANNEL_ID = "subflow_results"

    const val EXTRA_HISTORY_ID = "history_id"

    fun notifyReady(context: Context, results: List<SubtitleResult>, historyId: Long?) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, context.getString(R.string.notif_ready), NotificationManager.IMPORTANCE_DEFAULT)
        )
        val uris = FileUtils.writeShareFiles(context, results.map { it.fileName to it.content })
        nm.notify(NOTIF_ID, build(context, results.size, historyId, uris))
    }

    private fun build(context: Context, count: Int, historyId: Long?, shareUris: ArrayList<android.net.Uri>): Notification {
        val open = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(context, CHANNEL_ID)
            .setContentTitle(context.getString(R.string.notif_ready))
            .setContentText(context.getString(R.string.notif_ready_body, count))
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setAutoCancel(true)
            .setContentIntent(open)
            .addAction(saveAction(context, historyId))
            .apply { if (shareUris.isNotEmpty()) addAction(shareAction(context, shareUris)) }
            .build()
    }

    private fun saveAction(context: Context, historyId: Long?): Notification.Action {
        val pi = PendingIntent.getBroadcast(
            context, 1,
            Intent(context, NotificationActionReceiver::class.java)
                .setAction(NotificationActionReceiver.ACTION_SAVE)
                .apply { historyId?.let { putExtra(EXTRA_HISTORY_ID, it) } },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Action.Builder(null, context.getString(R.string.notif_action_save), pi).build()
    }

    private fun shareAction(context: Context, uris: ArrayList<android.net.Uri>): Notification.Action {
        val pi = PendingIntent.getActivity(
            context, 2, FileUtils.shareChooser(uris),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Action.Builder(null, context.getString(R.string.notif_action_share), pi).build()
    }
}

class NotificationActionReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_SAVE = "com.subflow.action.SAVE"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_SAVE) return
        val historyId = intent.getLongExtra(ResultNotifier.EXTRA_HISTORY_ID, -1L)
        // save off the main thread, onReceive can't do disk I/O inline
        val pending = goAsync()
        Thread {
            try {
                val results = if (historyId > 0) ResultStore.load(context, historyId) else PipelineRunner.results.value
                if (results.isNullOrEmpty()) {
                    context.getSystemService(NotificationManager::class.java).cancel(ResultNotifier.NOTIF_ID)
                } else {
                    val saved = results.count { FileUtils.saveToDownloads(context, it.fileName, it.content) }
                    updateToSaved(context, saved == results.size)
                }
            } finally {
                pending.finish()
            }
        }.start()
    }

    private fun updateToSaved(context: Context, ok: Boolean) {
        val nm = context.getSystemService(NotificationManager::class.java)
        // recreate the channel in case this runs in a cold process
        nm.createNotificationChannel(
            NotificationChannel("subflow_results", context.getString(R.string.notif_ready), NotificationManager.IMPORTANCE_DEFAULT)
        )
        val n = Notification.Builder(context, "subflow_results")
            .setContentTitle(context.getString(R.string.notif_ready))
            .setContentText(context.getString(if (ok) R.string.notif_saved else R.string.notif_save_failed))
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setAutoCancel(true)
            .build()
        nm.notify(ResultNotifier.NOTIF_ID, n)
    }
}
