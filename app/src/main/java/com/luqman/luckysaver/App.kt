package com.luqman.luckysaver

import android.app.Application
import android.webkit.CookieManager
import com.luqman.luckysaver.data.AppDatabase
import com.luqman.luckysaver.data.Quality
import com.luqman.luckysaver.data.SettingsStore
import com.luqman.luckysaver.download.DownloadNotifications
import com.luqman.luckysaver.download.StoryWatchWorker
import com.luqman.luckysaver.resolve.ApiResolver
import com.luqman.luckysaver.resolve.EmbedResolver
import com.luqman.luckysaver.resolve.IgSession
import com.luqman.luckysaver.resolve.RateLimiter
import com.luqman.luckysaver.resolve.RemoteConfig
import com.luqman.luckysaver.resolve.ResolverChain
import com.luqman.luckysaver.whatsapp.WaStatusStore
import com.luqman.luckysaver.youtube.ChannelWatchWorker
import com.luqman.luckysaver.youtube.YtExtractor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/** Manual DI container. Small app; no Hilt needed. */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        // Loads the WebView cookie store up front, so isLoggedIn is correct on the first frame.
        runCatching { CookieManager.getInstance().setAcceptCookie(true) }
        // Endpoint drift is the usual reason this app breaks; pick up any fix without a rebuild.
        scope.launch { remoteConfig.refresh() }
        scope.launch(Dispatchers.IO) {
            if (db.channels().count() > 0) ChannelWatchWorker.sync(this@App, watching = true)
        }
        // Keeps the schedule matching the setting, including after an update or a reboot.
        if (settings.current.storyWatchEnabled) {
            StoryWatchWorker.schedule(this, settings.current.storyIntervalHours)
        }
    }

    val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }
    val session: IgSession by lazy { IgSession(this) }
    val db: AppDatabase by lazy { AppDatabase.build(this) }
    val settings: SettingsStore by lazy { SettingsStore(this) }
    val whatsapp: WaStatusStore by lazy { WaStatusStore(this) }
    val youtube: YtExtractor by lazy { YtExtractor(http) }

    /** For work that has to outlive the screen that started it, such as a share with no UI. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val remoteConfig: RemoteConfig by lazy { RemoteConfig(this, http) }
    val rateLimiter: RateLimiter by lazy { RateLimiter(this) }
    val resolver: ResolverChain by lazy {
        ResolverChain(
            http,
            listOf(
                ApiResolver(
                    http, session,
                    endpoints = { remoteConfig.endpoints },
                    preferSmaller = { settings.current.quality == Quality.SMALLER },
                ),
                EmbedResolver(http, session) { remoteConfig.endpoints },
            ),
            rateLimiter = rateLimiter,
            onSessionExpired = {
                session.markExpired()
                DownloadNotifications.sessionExpired(this)
            },
            onRateLimited = {
                // A soft block says nothing about the session. Clear any expiry flag an earlier
                // build set from the same response, so the user isn't sent to log in for nothing.
                session.markValid()
                DownloadNotifications.clearSessionExpired(this)
            },
        )
    }
}
