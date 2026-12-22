package com.imad.itube.player

import android.app.Application
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.content.getSystemService
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import com.imad.itube.data.SkipSegment
import com.imad.itube.data.SponsorBlock
import com.imad.itube.data.YouTubeRepository
import com.imad.itube.data.model.VideoDetails
import com.imad.itube.data.net.PlayerFallback
import com.imad.itube.data.model.VideoItem
import com.imad.itube.data.store.LibraryStore
import com.imad.itube.data.store.SettingsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.schabi.newpipe.extractor.services.youtube.YoutubeParsingHelper
import org.schabi.newpipe.extractor.stream.StreamInfo

/** What the watch page and mini player render. */
data class WatchState(
    val item: VideoItem? = null,
    val details: VideoDetails? = null,
    val loading: Boolean = false,
    val error: String? = null,
    val qualities: List<QualityOption> = emptyList(),
    /** null means "Auto". */
    val selectedQuality: QualityOption? = null,
    /** What Auto currently resolves to. */
    val autoQuality: QualityOption? = null,
    val audioTracks: List<AudioTrackOption> = emptyList(),
    val selectedAudioTrack: AudioTrackOption? = null,
    val speed: Float = 1f,
    val loop: Boolean = false,
    val isLive: Boolean = false,
    val captions: List<CaptionOption> = emptyList(),
    /** null = captions off. */
    val selectedCaption: CaptionOption? = null,
    /** Playing a downloaded file; there are no details, qualities or related videos. */
    val offline: Boolean = false,
    /** Play-all queue (a playlist); empty when playing a single video. */
    val queue: List<VideoItem> = emptyList(),
    val queueIndex: Int = -1,
    val queueTitle: String? = null,
    val skipSegments: List<SkipSegment> = emptyList(),
    /** Live streams: the chosen HLS variant height, null for Auto. */
    val liveHeight: Int? = null,
) {
    val activeQuality: QualityOption? get() = selectedQuality ?: autoQuality
}

/**
 * Owns the single app-wide [ExoPlayer]. The watch page, mini player, PiP window and the media
 * notification ([PlaybackService]) all drive this one instance, which is what lets playback
 * continue seamlessly in the background.
 */
@OptIn(UnstableApi::class)
class PlayerController(
    private val app: Application,
    private val repository: YouTubeRepository,
    private val settings: SettingsStore,
    private val library: LibraryStore,
    private val sponsorBlock: SponsorBlock,
    private val scope: CoroutineScope,
) {
    val player: ExoPlayer = ExoPlayer.Builder(app, ITubeRenderersFactory(app))
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build(),
            /* handleAudioFocus = */ true,
        )
        .setHandleAudioBecomingNoisy(true)
        .setWakeMode(C.WAKE_MODE_NETWORK)
        .setSeekBackIncrementMs(10_000)
        .setSeekForwardIncrementMs(10_000)
        // Start playing after 1 s of video is buffered instead of ExoPlayer's 2.5 s, like YouTube.
        .setLoadControl(
            DefaultLoadControl.Builder()
                .setBufferDurationsMs(30_000, 50_000, 1_000, 2_000)
                .build(),
        )
        .build()

    private val sourceBuilder = MediaSourceBuilder()

    private val _state = MutableStateFlow(WatchState())
    val state: StateFlow<WatchState> = _state.asStateFlow()

    private var info: StreamInfo? = null

    /** Streams of the video now playing, for casting. */
    val currentInfo: StreamInfo? get() = info
    private var loadJob: Job? = null
    private var errorRetries = 0

    /** Stream-refused (403) recoveries for this video, and where the last one resumed. */
    private var recoveries = 0
    private var recoveredAt = -1L

    /** When the current stream URLs stop working (their `expire=`), and the network they were made for. */
    private var streamsExpireAt = Long.MAX_VALUE
    private var streamsNetwork: android.net.Network? = null
    private val skipped = HashSet<Long>()

    /** Shown by the UI as a snackbar, e.g. "Skipped sponsor". */
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val messages: SharedFlow<String> = _messages

    init {
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) onEnded()
                if (playbackState == Player.STATE_READY) errorRetries = 0
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                // Resuming after a long pause: stream URLs last about six hours. Get fresh ones
                // now rather than waiting for YouTube to refuse the next request.
                if (playWhenReady && System.currentTimeMillis() > streamsExpireAt - EXPIRY_MARGIN_MS) {
                    refreshStreams("stream URLs expired")
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.w(TAG, "Playback error", error)
                if (_state.value.offline) {
                    _state.update { it.copy(error = "Couldn't play this file: ${error.errorCodeName}") }
                    return
                }
                // YouTube refused a stream request (HTTP 403) partway through: get streams that
                // work and carry on from the same spot instead of showing an error.
                val refusedUrl = forbiddenUrl(error)
                if (refusedUrl != null && recoveries < MAX_RECOVERIES && _state.value.item != null && !_state.value.isLive) {
                    recoveries++
                    refreshStreams(onForbidden(refusedUrl))
                    return
                }
                // Other errors (and 403s that keep coming back): fetch fresh URLs once.
                if (errorRetries < 1 && _state.value.item != null) {
                    errorRetries++
                    val position = player.currentPosition
                    _state.value.item?.let { load(it, position, keepState = true) }
                } else {
                    _state.update { it.copy(error = describeError(error)) }
                }
            }
        })
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .build()
        scope.launch { sponsorTicker() }
    }

    /** The error code plus the underlying cause, so a screenshot says what actually failed. */
    private fun describeError(error: PlaybackException): String {
        var root: Throwable = error
        while (root.cause != null && root.cause !== root) root = root.cause!!
        val hint = when (root) {
            is java.net.UnknownHostException ->
                "Couldn't look up YouTube's video server. If you use Private DNS or an ad blocker, it may be blocking googlevideo.com."
            is java.net.SocketTimeoutException -> "YouTube's video server didn't answer in time."
            is java.net.ConnectException, is java.net.SocketException, is javax.net.ssl.SSLException ->
                "Couldn't connect to YouTube's video server (${root.javaClass.simpleName})."
            else -> root.message?.takeIf { root !== error }?.take(160)
        }
        return buildString {
            append("Playback error: ").append(error.errorCodeName)
            if (!hint.isNullOrBlank()) append("\n").append(hint)
            PlayerFallback.lastReport?.let { append("\n\nBackup methods: ").append(it) }
        }
    }

    /** The stream URL YouTube answered 403 for, if that is what [error] is. */
    private fun forbiddenUrl(error: PlaybackException): String? {
        var e: Throwable? = error
        while (e != null) {
            if (e is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException && e.responseCode == 403) {
                return e.dataSpec.uri.toString()
            }
            e = e.cause?.takeIf { it !== e }
        }
        return null
    }

    /**
     * Works out why [url] was refused and makes the next stream request avoid it. Returns the
     * reason, for the log.
     *
     * - The URLs expired (paused for hours) or the phone changed network (URLs are tied to the IP
     *   they were made for): fresh URLs from the same client are all it takes.
     * - A backup client's URL (VPN): that client is dropped for the session and the next is tried.
     * - A fresh VISIONOS URL on the same network: YouTube's "first megabyte only" experiment, which
     *   is what stops videos after 30 to 60 seconds now and then. The backup clients are used for
     *   a while (see PlayerFallback.markNormalStreamsRefused).
     */
    private fun onForbidden(url: String): String {
        val normalClient = YoutubeParsingHelper.isVisionOsStreamingUrl(url)
        return when {
            System.currentTimeMillis() > streamsExpireAt - EXPIRY_MARGIN_MS -> "stream URLs expired"
            networkChanged() -> "network changed"
            !normalClient && PlayerFallback.markLastUsedBad() != null -> "backup client refused"
            normalClient -> {
                PlayerFallback.markNormalStreamsRefused()
                "VISIONOS streams refused"
            }
            else -> "stream refused"
        }
    }

    private fun activeNetwork(): android.net.Network? =
        runCatching { app.getSystemService<ConnectivityManager>()?.activeNetwork }.getOrNull()

    private fun networkChanged(): Boolean {
        val then = streamsNetwork ?: return false
        val now = activeNetwork() ?: return false
        return then != now
    }

    /** Fetches the video's streams again and continues from where it was, keeping quality and captions. */
    private fun refreshStreams(reason: String) {
        val item = _state.value.item ?: return
        if (_state.value.offline || _state.value.isLive) return
        val position = player.currentPosition.coerceAtLeast(0)
        Log.w(TAG, "Refreshing streams at ${position}ms: $reason")
        recoveredAt = position
        streamsExpireAt = Long.MAX_VALUE
        load(item, position, keepState = true)
    }

    /** `expire=` (seconds) of a googlevideo URL, in ms, or null. */
    private fun expiryOf(url: String?): Long? {
        if (url == null || !url.contains("googlevideo.com")) return null
        val v = Uri.parse(url).getQueryParameter("expire")
            ?: Regex("/expire/(\\d+)").find(url)?.groupValues?.get(1)
        return v?.toLongOrNull()?.times(1000)
    }

    // ---- public API ---------------------------------------------------------------------

    fun play(item: VideoItem) = playInternal(item, queue = emptyList(), index = -1, queueTitle = null)

    /** "Play all": plays [items] in order starting at [index]. */
    fun playQueue(items: List<VideoItem>, index: Int = 0, title: String? = null) {
        if (items.isEmpty()) return
        playInternal(items[index.coerceIn(items.indices)], items, index.coerceIn(items.indices), title)
    }

    private fun playInternal(item: VideoItem, queue: List<VideoItem>, index: Int, queueTitle: String?) {
        val current = _state.value
        if (current.item?.url == item.url && player.mediaItemCount > 0 && current.error == null && !current.offline) {
            if (queue.isNotEmpty()) _state.update { it.copy(queue = queue, queueIndex = index, queueTitle = queueTitle) }
            player.play()
            return
        }
        errorRetries = 0
        recoveries = 0
        recoveredAt = -1L
        streamsExpireAt = Long.MAX_VALUE
        streamsNetwork = null
        skipped.clear()
        player.stop()
        player.clearMediaItems()
        info = null
        clearLiveQuality()
        _state.value = WatchState(
            item = item,
            loading = true,
            speed = settings.settings.value.defaultSpeed,
            queue = queue,
            queueIndex = index,
            queueTitle = queueTitle,
        )
        load(item, startPosition = 0L, keepState = false)
        startService()
    }

    /** Plays a downloaded file. */
    fun playLocal(item: VideoItem, uri: Uri) {
        loadJob?.cancel()
        errorRetries = 0
        streamsExpireAt = Long.MAX_VALUE
        info = null
        player.stop()
        player.clearMediaItems()
        _state.value = WatchState(item = item, offline = true, speed = settings.settings.value.defaultSpeed)
        val metadata = MediaMetadata.Builder()
            .setTitle(item.title)
            .setDisplayTitle(item.title)
            .setArtist(item.channelName)
            .setArtworkUri(item.thumbnail?.let(Uri::parse))
            .build()
        player.setMediaSource(sourceBuilder.local(app, uri, item.url, metadata))
        player.playbackParameters = PlaybackParameters(_state.value.speed)
        player.prepare()
        player.playWhenReady = true
        startService()
    }

    fun playUrl(url: String) = play(VideoItem(url = url, title = ""))

    fun retry() {
        val item = _state.value.item ?: return
        if (_state.value.offline) return
        errorRetries = 0
        recoveries = 0
        _state.update { it.copy(error = null, loading = true) }
        load(item, player.currentPosition.coerceAtLeast(0), keepState = true)
    }

    fun selectQuality(option: QualityOption?) {
        _state.update { it.copy(selectedQuality = option) }
        rebuildSource()
    }

    /**
     * Live streams come as one HLS playlist with a variant per resolution, so their qualities are
     * the video tracks the player found in it (highest first), not the extractor's stream list.
     */
    fun liveQualities(): List<Int> =
        player.currentTracks.groups
            .filter { it.type == C.TRACK_TYPE_VIDEO }
            .flatMap { g -> (0 until g.length).map { g.getTrackFormat(it).height } }
            .filter { it > 0 }
            .distinct()
            .sortedDescending()

    /** The height the live stream is playing at right now. */
    fun liveCurrentHeight(): Int? = player.videoFormat?.height?.takeIf { it > 0 }

    /** Pins a live stream to one resolution (the best variant at that height), or back to Auto. */
    fun selectLiveQuality(height: Int?) {
        val params = player.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_VIDEO)
        if (height != null) {
            val group = player.currentTracks.groups.firstOrNull { g ->
                g.type == C.TRACK_TYPE_VIDEO && (0 until g.length).any { g.getTrackFormat(it).height == height }
            }
            if (group != null) {
                val index = (0 until group.length)
                    .filter { group.getTrackFormat(it).height == height }
                    .maxByOrNull { group.getTrackFormat(it).bitrate }!!
                params.setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index))
            }
        }
        player.trackSelectionParameters = params.build()
        _state.update { it.copy(liveHeight = height) }
    }

    private fun clearLiveQuality() {
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
            .build()
    }

    fun selectAudioTrack(option: AudioTrackOption) {
        _state.update { it.copy(selectedAudioTrack = option) }
        rebuildSource()
    }

    fun setSpeed(speed: Float) {
        player.playbackParameters = PlaybackParameters(speed)
        _state.update { it.copy(speed = speed) }
    }

    fun setLoop(loop: Boolean) {
        player.repeatMode = if (loop) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        _state.update { it.copy(loop = loop) }
    }

    val hasNext: Boolean
        get() {
            val s = _state.value
            return (s.queueIndex >= 0 && s.queueIndex < s.queue.lastIndex) ||
                s.details?.related?.any { it is VideoItem } == true
        }

    fun playNext() {
        val s = _state.value
        if (s.queueIndex >= 0 && s.queueIndex < s.queue.lastIndex) {
            val i = s.queueIndex + 1
            playInternal(s.queue[i], s.queue, i, s.queueTitle)
            return
        }
        val next = s.details?.related?.filterIsInstance<VideoItem>()?.firstOrNull { !it.isLive } ?: return
        play(next)
    }

    fun playPrevious() {
        val s = _state.value
        if (player.currentPosition > 3_000 || s.queueIndex <= 0) {
            player.seekTo(0)
        } else {
            val i = s.queueIndex - 1
            playInternal(s.queue[i], s.queue, i, s.queueTitle)
        }
    }

    fun playQueueItem(index: Int) {
        val s = _state.value
        if (index in s.queue.indices) playInternal(s.queue[index], s.queue, index, s.queueTitle)
    }

    fun selectCaption(option: CaptionOption?) {
        _state.update { it.copy(selectedCaption = option) }
        settings.update { it.copy(captionsLanguage = option?.languageTag) }
        applyCaptionSelection(option)
    }

    private fun applyCaptionSelection(option: CaptionOption?) {
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, option == null)
            .setPreferredTextLanguage(option?.languageTag)
            .setPreferredTextRoleFlags(if (option?.autoGenerated == true) C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND else C.ROLE_FLAG_CAPTION)
            .build()
    }

    /** Stops playback entirely (the mini player's ✕). */
    fun close() {
        loadJob?.cancel()
        streamsExpireAt = Long.MAX_VALUE
        player.stop()
        player.clearMediaItems()
        info = null
        _state.value = WatchState()
        app.stopService(Intent(app, PlaybackService::class.java))
    }

    /**
     * Turns video decoding off while the app is in the background, so background play only
     * downloads and decodes audio. Turned back on when the video is visible again.
     */
    fun setVideoTrackEnabled(enabled: Boolean) {
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, !enabled)
            .build()
    }

    // ---- internals ----------------------------------------------------------------------

    private fun load(item: VideoItem, startPosition: Long, keepState: Boolean) {
        loadJob?.cancel()
        loadJob = scope.launch {
            try {
                val newInfo = streamInfoWithFallback(item.url)
                info = newInfo
                val details = repository.details(newInfo)
                val qualities = StreamSelector.qualities(newInfo)
                val audioTracks = StreamSelector.audioTracks(newInfo)
                val captions = StreamSelector.captions(newInfo)
                val prev = _state.value
                val wantedCaption = if (keepState) {
                    prev.selectedCaption?.let { sel -> captions.firstOrNull { it.languageTag == sel.languageTag } }
                } else {
                    settings.settings.value.captionsLanguage?.let { lang -> captions.firstOrNull { it.languageTag == lang } }
                }
                val auto = StreamSelector.autoQuality(qualities, preferredHeight())
                _state.value = prev.copy(
                    item = details.toVideoItem().copy(thumbnail = details.thumbnail ?: item.thumbnail),
                    details = details,
                    loading = false,
                    error = null,
                    qualities = qualities,
                    autoQuality = auto,
                    selectedQuality = if (keepState) {
                        prev.selectedQuality?.let { sel -> qualities.firstOrNull { it.label == sel.label } }
                    } else {
                        null
                    },
                    audioTracks = audioTracks,
                    selectedAudioTrack = if (keepState) {
                        prev.selectedAudioTrack?.let { sel -> audioTracks.firstOrNull { it.id == sel.id } }
                    } else {
                        null
                    },
                    isLive = details.isLive,
                    captions = captions,
                    selectedCaption = wantedCaption,
                )
                library.addToHistory(details.toVideoItem())
                applyCaptionSelection(wantedCaption)
                prepare(startPosition)
                if (settings.settings.value.sponsorBlock && !details.isLive) {
                    val segments = sponsorBlock.segments(details.id)
                    if (_state.value.item?.url == details.url) _state.update { it.copy(skipSegments = segments) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't load ${item.url}", e)
                _state.update { it.copy(loading = false, error = friendlyError(e)) }
            }
        }
    }

    /**
     * The video's streams. When they came from a backup client and the extractor couldn't use
     * that answer (it fails with "Could not get any stream"), that client is dropped and the next
     * one is asked; when none is left the normal client is used again.
     */
    private suspend fun streamInfoWithFallback(url: String): StreamInfo {
        var attempts = 0
        while (true) {
            try {
                return repository.streamInfo(url)
            } catch (e: org.schabi.newpipe.extractor.exceptions.ExtractionException) {
                // Not for "private", "age-restricted" and the like: another client won't change those.
                if (e is org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException) throw e
                attempts++
                val bad = PlayerFallback.markLastUsedBad()
                when {
                    bad != null && attempts <= MAX_BACKUP_ATTEMPTS ->
                        Log.w(TAG, "Backup client $bad gave no usable streams, trying the next", e)
                    PlayerFallback.bypassNormalClient() && attempts <= MAX_BACKUP_ATTEMPTS + 1 -> {
                        Log.w(TAG, "No backup client worked, back to the normal client", e)
                        PlayerFallback.clearNormalStreamsRefused()
                    }
                    else -> throw e
                }
            }
        }
    }

    private fun rebuildSource() {
        if (info == null) return
        prepare(player.currentPosition.coerceAtLeast(0), keepPlayWhenReady = true)
    }

    private fun prepare(startPosition: Long, keepPlayWhenReady: Boolean = false) {
        val info = info ?: return
        val s = _state.value
        val video = s.activeQuality?.stream
        val audio = (s.selectedAudioTrack ?: s.audioTracks.firstOrNull())?.stream
        val metadata = MediaMetadata.Builder()
            .setTitle(info.name)
            .setDisplayTitle(info.name)
            .setArtist(info.uploaderName)
            .setArtworkUri(s.details?.thumbnail?.let(Uri::parse))
            .build()
        try {
            val source = sourceBuilder.build(info, video, audio, s.captions, metadata)
            val playWhenReady = if (keepPlayWhenReady) player.playWhenReady else true
            streamsExpireAt = listOfNotNull(expiryOf(video?.content), expiryOf(audio?.content), expiryOf(info.hlsUrl))
                .minOrNull() ?: Long.MAX_VALUE
            streamsNetwork = activeNetwork()
            player.setMediaSource(source, startPosition)
            player.playbackParameters = PlaybackParameters(s.speed)
            player.repeatMode = if (s.loop) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
            player.prepare()
            player.playWhenReady = playWhenReady
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't build media source", e)
            _state.update { it.copy(error = e.message ?: "This video can't be played") }
        }
    }

    /** Skips SponsorBlock segments as playback reaches them. */
    private suspend fun sponsorTicker() {
        while (true) {
            delay(400)
            // A recovery counts as done once the video has played on well past that point, so a
            // later, unrelated 403 gets its own full set of attempts.
            if (recoveredAt >= 0 && player.isPlaying && player.currentPosition > recoveredAt + 20_000) {
                recoveries = 0
                recoveredAt = -1L
            }
            val segments = _state.value.skipSegments
            if (segments.isEmpty() || !player.isPlaying) continue
            val pos = player.currentPosition
            val seg = segments.firstOrNull { pos >= it.startMs && pos < it.endMs - 500 } ?: continue
            if (!skipped.add(seg.startMs)) continue
            player.seekTo(seg.endMs)
            _messages.tryEmit("Skipped ${SponsorBlock.label(seg.category)}")
        }
    }

    private fun onEnded() {
        val s = _state.value
        if (!s.loop && settings.settings.value.autoplay) playNext()
    }

    private fun preferredHeight(): Int {
        val metered = app.getSystemService<ConnectivityManager>()?.isActiveNetworkMetered == true
        val st = settings.settings.value
        return if (metered) st.mobileDataQuality else st.defaultQuality
    }

    private fun startService() {
        try {
            app.startService(Intent(app, PlaybackService::class.java))
        } catch (e: IllegalStateException) {
            // Not allowed from the background; the service is already running in that case.
            Log.w(TAG, "Couldn't start playback service", e)
        }
    }

    private fun friendlyError(e: Exception): String {
        val message = com.imad.itube.data.playbackErrorMessage(e)
        if (!message.startsWith("Could not get any stream")) return message
        return "YouTube didn't give iTube a stream it can play for this video. Tap retry." +
            (PlayerFallback.lastReport?.let { "\n\nBackup methods: $it" } ?: "")
    }

    private companion object {
        const val TAG = "PlayerController"

        /** 403s in a row one video may recover from before the error is shown. */
        const val MAX_RECOVERIES = 6

        /** Backup clients one load may go through after the extractor rejects an answer. */
        const val MAX_BACKUP_ATTEMPTS = 6

        /** Refresh URLs this long before they expire. */
        const val EXPIRY_MARGIN_MS = 60_000L
    }
}
