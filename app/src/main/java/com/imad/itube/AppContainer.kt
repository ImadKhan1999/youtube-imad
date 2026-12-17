package com.imad.itube

import android.app.Application
import com.imad.itube.account.AccountStore
import com.imad.itube.account.YouTubeAccount
import com.imad.itube.data.YouTubeRepository
import com.imad.itube.data.net.NewPipeDownloader
import com.imad.itube.data.store.LibraryStore
import com.imad.itube.data.store.SettingsStore
import com.imad.itube.player.PlayerController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization
import java.util.Locale
import java.util.concurrent.TimeUnit

/** Hand-rolled dependency container, created once by [ITubeApp]. */
class AppContainer(val app: Application) {

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val okHttp: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .dns(com.imad.itube.data.net.FallbackDns)
        .build()

    val downloader = NewPipeDownloader(app, okHttp)

    val settings = SettingsStore(app, appScope)
    val library = LibraryStore(app, appScope)
    val repository = YouTubeRepository()
    val avatars = com.imad.itube.data.AvatarCache()
    val downloadStore = com.imad.itube.download.DownloadStore(app, appScope)
    val downloads = com.imad.itube.download.DownloadManager(app, downloadStore, settings, okHttp)
    val sponsorBlock = com.imad.itube.data.SponsorBlock(okHttp)
    val dislikes = com.imad.itube.data.ReturnYouTubeDislike(okHttp)
    val player = PlayerController(app, repository, settings, library, sponsorBlock, appScope)
    val accountStore = AccountStore(app, appScope).also { store ->
        downloader.accountCookies = { store.account.value?.cookies }
    }
    val account = YouTubeAccount(okHttp, accountStore)
    val accountComments = com.imad.itube.account.AccountComments(account)
    val liveChat = com.imad.itube.account.LiveChat(account)
    val cast = com.imad.itube.cast.CastController(app, player, appScope)
    val uploadAlerts = com.imad.itube.notify.UploadAlerts(app)
    val updater = com.imad.itube.update.Updater(app, okHttp)

    /** A fresh Shorts feed (each visit to the Shorts tab starts a new one). */
    fun shortsFeed() = com.imad.itube.data.ShortsFeed(repository, account)

    /** The Shorts tab's feed, kept for the whole session and loaded ahead of time. */
    val shorts = com.imad.itube.data.ShortsSession(::shortsFeed, repository, appScope)

    /** Latest uploads from subscriptions, cached on disk so the tab opens instantly. */
    val subscriptionFeed = com.imad.itube.data.SubscriptionFeed(app, repository, appScope)

    /** Fetches the profile and copies the account's subscriptions into the library. */
    fun onSignedIn() {
        appScope.launch {
            runCatching { accountStore.save(account.profile()) }
            syncSubscriptions()
        }
    }

    suspend fun syncSubscriptions(): Result<Int> = runCatching {
        val subs = account.subscriptions()
        library.mergeSubscriptions(subs)
        subs.size
    }

    /** Subscribes or unsubscribes here, and on the YouTube account when signed in. */
    fun toggleSubscription(channel: com.imad.itube.data.model.ChannelItem) {
        val subscribe = !library.isSubscribed(channel.url)
        library.toggleSubscription(channel)
        appScope.launch { runCatching { account.setSubscribed(channel.url, subscribe) } }
    }

    /** Re-reads the account's name, photo and channel. */
    fun refreshProfile() {
        appScope.launch { runCatching { accountStore.save(account.profile()) } }
    }

    /** Saves or unsaves a video here, and in the account's Watch later when signed in. */
    fun toggleWatchLater(video: com.imad.itube.data.model.VideoItem) {
        val add = library.data.value.watchLater.none { it.url == video.url }
        library.toggleWatchLater(video)
        syncWatchLater(video, add)
    }

    /** Removes a video from Watch later here and on the account, wherever it was saved. */
    fun removeFromWatchLater(video: com.imad.itube.data.model.VideoItem) {
        if (library.data.value.watchLater.any { it.url == video.url }) library.toggleWatchLater(video)
        syncWatchLater(video, add = false)
    }

    private fun syncWatchLater(video: com.imad.itube.data.model.VideoItem, add: Boolean) {
        val id = videoIdOf(video.url) ?: return
        appScope.launch { runCatching { account.editPlaylist("WL", id, add) } }
    }

    fun signOut() {
        accountStore.save(null)
        android.webkit.CookieManager.getInstance().removeAllCookies(null)
    }

    init {
        cast.init()
        val locale = Locale.getDefault()
        NewPipe.init(
            downloader,
            Localization.fromLocale(locale),
            ContentCountry(locale.country.ifBlank { "US" }),
        )
        appScope.launch {
            settings.settings.map { it.uploadAlerts }.distinctUntilChanged().collect { on ->
                runCatching { uploadAlerts.schedule(on) }
            }
        }
        appScope.launch {
            // Once the home feed has had its turn on the network, get Subscriptions and the first Shorts ready.
            kotlinx.coroutines.delay(3_000)
            library.loaded.first { it }
            library.data.value.subscriptions.takeIf { it.isNotEmpty() }?.let { subscriptionFeed.load(it) }
            kotlinx.coroutines.delay(2_000)
            shorts.warm()
        }
        appScope.launch {
            settings.settings.collect { s ->
                downloader.youtubeCookies = if (s.restrictedMode) NewPipeDownloader.RESTRICTED_MODE_COOKIE else ""
            }
        }
    }
}

/** The 11-character id of a watch / shorts / youtu.be URL, or null. */
fun videoIdOf(url: String): String? {
    val id = when {
        "v=" in url -> url.substringAfter("v=")
        "/shorts/" in url -> url.substringAfter("/shorts/")
        "youtu.be/" in url -> url.substringAfter("youtu.be/")
        else -> return null
    }.take(11)
    return id.takeIf { it.length == 11 }
}
