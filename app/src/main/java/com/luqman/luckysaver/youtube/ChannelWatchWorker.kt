package com.luqman.luckysaver.youtube

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.luqman.luckysaver.App
import com.luqman.luckysaver.core.YtFeed
import com.luqman.luckysaver.core.YtKind
import com.luqman.luckysaver.core.YtLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Saves new uploads from watched YouTube channels. Each check is one plain GET of the channel's
 * public feed, with no login, so unlike the Instagram story watch there is no account to protect.
 * New videos go through the same one-at-a-time chain as a playlist.
 */
class ChannelWatchWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    private val app get() = applicationContext as App

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val channels = app.db.channels().all()
        if (channels.isEmpty()) return@withContext Result.success()
        var reached = 0
        for (channel in channels) {
            val xml = try {
                val request = Request.Builder().url(YtFeed.url(channel.channelId)).build()
                app.http.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    resp.body?.string()
                }
            } catch (e: IOException) {
                null
            } ?: continue
            reached++

            val entries = YtFeed.parse(xml)
            val keys = entries.associateBy { YtDownloadWorker.keyFor(it.videoId, channel.audioOnly) }
            // existingKeys counts removed rows too, so a video the user deleted never comes back.
            val known = app.db.downloads().existingKeys(keys.keys.toList()).mapNotNull { keys[it]?.videoId }.toSet()
            val fresh = YtFeed.newEntries(entries, channel.addedAt, known)
            if (fresh.isNotEmpty()) {
                YtDownloadWorker.enqueuePlaylist(
                    applicationContext,
                    listId = channel.channelId,
                    entries = fresh.map {
                        YtPlaylistEntry(
                            link = YtLink(it.videoId, YtKind.VIDEO),
                            title = it.title,
                            channel = it.channel.ifBlank { channel.name },
                            durationSec = 0,
                            thumbnailUrl = YtExtractor.thumbnailUrl(it.videoId),
                        )
                    },
                    audioOnly = channel.audioOnly,
                    maxHeight = app.settings.current.ytMaxHeight,
                    chainName = "yt-channel-${channel.channelId}",
                    // Appends behind a run that is still downloading rather than dropping the new videos.
                    policy = ExistingWorkPolicy.APPEND_OR_REPLACE,
                )
            }
            app.db.channels().recordCheck(channel.channelId, System.currentTimeMillis(), fresh.size)
        }
        // Nothing reachable at all is a network problem worth another try; a partial run is done.
        if (reached == 0 && runAttemptCount < 3) Result.retry() else Result.success()
    }

    companion object {
        private const val WORK = "yt-channel-watch"
        private const val EVERY_HOURS = 6L

        /** Starts or stops the schedule to match whether any channel is being watched. */
        fun sync(context: Context, watching: Boolean) {
            val manager = WorkManager.getInstance(context)
            if (!watching) {
                manager.cancelUniqueWork(WORK)
                return
            }
            val wifiOnly = (context.applicationContext as App).settings.current.wifiOnly
            val request = PeriodicWorkRequestBuilder<ChannelWatchWorker>(EVERY_HOURS, TimeUnit.HOURS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                        .build()
                )
                .build()
            manager.enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.UPDATE, request)
        }
    }
}
