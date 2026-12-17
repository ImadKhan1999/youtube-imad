package com.imad.itube.data

import androidx.core.text.HtmlCompat
import com.imad.itube.data.model.ChannelDetails
import com.imad.itube.data.model.Chapter
import com.imad.itube.data.model.ChannelItem
import com.imad.itube.data.model.ChannelTab
import com.imad.itube.data.model.CommentItem
import com.imad.itube.data.model.CommentsPage
import com.imad.itube.data.model.FeedItem
import com.imad.itube.data.model.ItemPage
import com.imad.itube.data.model.PlaylistDetails
import com.imad.itube.data.model.VideoDetails
import com.imad.itube.data.model.VideoItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import org.schabi.newpipe.extractor.InfoItem
import org.schabi.newpipe.extractor.ListExtractor.InfoItemsPage
import org.schabi.newpipe.extractor.Page
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.StreamingService
import org.schabi.newpipe.extractor.channel.ChannelInfo
import org.schabi.newpipe.extractor.channel.tabs.ChannelTabInfo
import org.schabi.newpipe.extractor.comments.CommentsInfo
import org.schabi.newpipe.extractor.comments.CommentsInfoItem
import org.schabi.newpipe.extractor.feed.FeedInfo
import org.schabi.newpipe.extractor.kiosk.KioskInfo
import org.schabi.newpipe.extractor.linkhandler.ListLinkHandler
import org.schabi.newpipe.extractor.linkhandler.SearchQueryHandler
import org.schabi.newpipe.extractor.playlist.PlaylistInfo
import org.schabi.newpipe.extractor.search.SearchInfo
import org.schabi.newpipe.extractor.services.youtube.linkHandler.YoutubeSearchQueryHandlerFactory
import org.schabi.newpipe.extractor.stream.Description
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem

/** The YouTube categories iTube shows as home chips and Explore tiles. */
enum class Kiosk(val id: String, val title: String) {
    Music("trending_music", "Music"),
    Gaming("trending_gaming", "Gaming"),
    Live("live", "Live"),
    Podcasts("trending_podcasts_episodes", "Podcasts"),
    Movies("trending_movies_and_shows", "Movies & TV"),
    Trending("Trending", "Trending"),
}

enum class SearchFilter(val filter: String?, val label: String) {
    All(YoutubeSearchQueryHandlerFactory.ALL, "All"),
    Videos(YoutubeSearchQueryHandlerFactory.VIDEOS, "Videos"),
    Channels(YoutubeSearchQueryHandlerFactory.CHANNELS, "Channels"),
    Playlists(YoutubeSearchQueryHandlerFactory.PLAYLISTS, "Playlists"),
}

/**
 * All network reads go through here. Every call runs on [Dispatchers.IO] and maps
 * NewPipeExtractor types into iTube's own models.
 */
class YouTubeRepository {

    private val yt: StreamingService get() = ServiceList.YouTube

    // ---- Kiosks / home ----------------------------------------------------------------

    suspend fun kiosk(kiosk: Kiosk): ItemPage<FeedItem> = io {
        if (kiosk == Kiosk.Trending) return@io trending()
        val url = yt.kioskList.getListLinkHandlerFactoryByType(kiosk.id).fromId(kiosk.id).url
        // KioskInfo.getInfo also reads the kiosk's page title, and YouTube's podcasts page no
        // longer has one ("Could not get channel name"), which failed the whole list. Only the
        // videos are needed, so read the first page straight from the extractor.
        val first = runCatching {
            val extractor = yt.kioskList.getExtractorByUrl(url, null)
            extractor.fetchPage()
            val page = extractor.initialPage
            val items: List<FeedItem> = page.items.filterIsInstance<StreamInfoItem>().filterNot { it.isAd() }.map { it.toVideoItem() }
            val next = if (page.hasNextPage()) page.nextPage.validOrNull() else null
            ItemPage(items, next?.let { KioskCursor(url, it) })
        }
        // If YouTube's podcasts page can't be read at all, show podcast episodes from search instead.
        if (kiosk == Kiosk.Podcasts && first.getOrNull()?.items.isNullOrEmpty()) {
            return@io runCatching { podcastSearch() }.getOrElse { first.getOrThrow() }
        }
        first.getOrThrow()
    }

    /**
     * YouTube retired its Trending page (with its "Now" and "Videos" tabs) in 2025 and replaced
     * it with per-category charts, so the old trending extractor only fails with "Could not get
     * "Now" or "Videos" trending tab". Trending is now built from those charts: trending music,
     * gaming, movies & TV and podcasts, interleaved.
     */
    private suspend fun trending(): ItemPage<FeedItem> = coroutineScope {
        val parts = TRENDING_PARTS.map { k -> async { runCatching { kiosk(k) }.getOrNull() } }.awaitAll()
        val lists = parts.map { it?.items.orEmpty().filter { item -> item !is VideoItem || !item.isShort } }
        if (lists.all { it.isEmpty() }) throw IllegalStateException("Couldn't load Trending")
        val cursors = parts.mapNotNull { it?.next as? KioskCursor }
        ItemPage(interleave(lists).distinctBy { it.url }, cursors.takeIf { it.isNotEmpty() }?.let(::MixCursor))
    }

    /** Fallback when YouTube's podcasts page has no episodes we can read: full podcast episodes from search. */
    private suspend fun podcastSearch(): ItemPage<FeedItem> {
        return search("podcast full episode", SearchFilter.Videos).onlyEpisodes()
    }

    private fun ItemPage<FeedItem>.onlyEpisodes() =
        copy(items = items.filter { it is VideoItem && !it.isShort && !it.isLive })

    suspend fun kioskMore(cursor: Any): ItemPage<FeedItem> = io {
        if (cursor is SearchCursor) return@io searchMore(cursor).onlyEpisodes()
        if (cursor is MixCursor) return@io coroutineScope {
            val parts = cursor.parts.map { c -> async { runCatching { kioskMore(c) }.getOrNull() } }.awaitAll()
            val next = parts.mapNotNull { it?.next as? KioskCursor }
            ItemPage(
                interleave(parts.map { it?.items.orEmpty() }).distinctBy { it.url },
                next.takeIf { it.isNotEmpty() }?.let(::MixCursor),
            )
        }
        val c = cursor as KioskCursor
        val page = KioskInfo.getMoreItems(yt, c.url, c.page)
        ItemPage(page.items.filterNot { it.isAd() }.map { it.toVideoItem() }, page.nextPageOrNull()?.let { KioskCursor(c.url, it) })
    }

    /**
     * Everything the signed-out "All" feed picks from: the first two pages of several category
     * charts. HomeFeed shuffles it and puts videos you haven't seen first.
     */
    suspend fun homePool(): List<FeedItem> = coroutineScope {
        val sources = listOf(Kiosk.Music, Kiosk.Gaming, Kiosk.Movies, Kiosk.Podcasts, Kiosk.Live)
        val firsts = sources.map { k -> async { runCatching { kiosk(k) }.getOrNull() } }.awaitAll()
        val seconds = firsts.map { page ->
            async { page?.next?.let { c -> runCatching { kioskMore(c).items }.getOrNull() }.orEmpty() }
        }.awaitAll()
        val lists = firsts.mapIndexed { i, page -> page?.items.orEmpty() + seconds[i] }
        if (lists.all { it.isEmpty() }) throw IllegalStateException("Couldn't load the home feed")
        lists.flatten().distinctBy { it.url }
    }

    // ---- Search ------------------------------------------------------------------------

    suspend fun suggestions(query: String): List<String> = io {
        if (query.isBlank()) emptyList() else yt.suggestionExtractor.suggestionList(query)
    }

    suspend fun search(query: String, filter: SearchFilter): ItemPage<FeedItem> = io {
        val handler = yt.searchQHFactory.fromQuery(
            query,
            listOfNotNull(filter.filter),
            "",
        )
        val info = SearchInfo.getInfo(yt, handler)
        ItemPage(info.relatedItems.toFeedItems(), info.nextPage.validOrNull()?.let { SearchCursor(handler, it) })
    }

    suspend fun searchMore(cursor: Any): ItemPage<FeedItem> = io {
        val c = cursor as SearchCursor
        val page = SearchInfo.getMoreItems(yt, c.handler, c.page)
        ItemPage(page.items.toFeedItems(), page.nextPageOrNull()?.let { SearchCursor(c.handler, it) })
    }

    // ---- Videos ------------------------------------------------------------------------

    suspend fun streamInfo(url: String): StreamInfo = io { StreamInfo.getInfo(yt, url) }

    fun details(info: StreamInfo): VideoDetails {
        val description: Description? = info.description
        return VideoDetails(
            url = info.url,
            id = info.id,
            title = info.name.orEmpty(),
            description = description?.content().orEmpty(),
            descriptionIsHtml = description?.type() == Description.Type.HTML,
            viewCount = info.viewCount,
            likeCount = info.likeCount,
            uploadedText = info.textualUploadDate,
            uploadedAt = runCatching { info.uploadDate?.instant?.toEpochMilli() }.getOrNull(),
            channelName = info.uploaderName.orEmpty(),
            channelUrl = info.uploaderUrl.orEmpty(),
            channelAvatar = info.uploaderAvatars.best(88),
            channelSubscribers = info.uploaderSubscriberCount,
            channelVerified = info.isUploaderVerified,
            thumbnail = info.thumbnails.best(),
            duration = info.duration,
            isLive = info.streamType.isLive(),
            tags = info.tags.orEmpty(),
            category = info.category,
            related = info.relatedItems.orEmpty().toFeedItems(),
            chapters = runCatching { chapters(info, description) }.getOrDefault(emptyList()),
        )
    }

    /**
     * The uploader's chapters: YouTube's own chapter list when the extractor found one, otherwise
     * the timestamps in the description, using YouTube's rule (starts at 0:00, at least 3 of them).
     */
    private fun chapters(info: StreamInfo, description: Description?): List<Chapter> {
        val segments = runCatching { info.streamSegments }.getOrNull().orEmpty()
        if (segments.size >= 2) {
            return segments
                .map { Chapter(it.title.orEmpty().trim(), it.startTimeSeconds * 1000L, it.previewUrl) }
                .sortedBy { it.startMs }
        }
        val raw = description?.content() ?: return emptyList()
        val text = if (description.type() == Description.Type.HTML) {
            HtmlCompat.fromHtml(raw, HtmlCompat.FROM_HTML_MODE_LEGACY).toString()
        } else raw
        val timestamp = Regex("""^[\s\-•*(\[]*((?:\d+:)?\d{1,2}:\d{2})[\s)\]\-–—:|.]*(.+)$""")
        val found = text.lineSequence().mapNotNull { line ->
            val m = timestamp.find(line.trim()) ?: return@mapNotNull null
            val parts = m.groupValues[1].split(':').map { it.toLongOrNull() ?: return@mapNotNull null }
            val seconds = parts.fold(0L) { acc, v -> acc * 60 + v }
            val title = m.groupValues[2].trim()
            if (title.isEmpty()) null else Chapter(title, seconds * 1000L)
        }.distinctBy { it.startMs }.sortedBy { it.startMs }.toList()
        val durationMs = info.duration * 1000L
        return if (found.size >= 3 && found.first().startMs == 0L && (durationMs <= 0 || found.last().startMs < durationMs)) found else emptyList()
    }

    suspend fun comments(videoUrl: String): CommentsPage = io {
        val info = CommentsInfo.getInfo(yt, videoUrl)
        CommentsPage(
            comments = info.relatedItems.map { it.toComment(videoUrl) },
            next = info.nextPage.validOrNull()?.let { CommentsCursor(videoUrl, it) },
            totalCount = info.commentsCount,
            disabled = info.isCommentsDisabled,
        )
    }

    suspend fun commentsMore(cursor: Any): CommentsPage = io {
        val c = cursor as CommentsCursor
        val page = CommentsInfo.getMoreItems(yt, c.url, c.page)
        CommentsPage(
            comments = page.items.map { it.toComment(c.url) },
            next = page.nextPageOrNull()?.let { CommentsCursor(c.url, it) },
            totalCount = -1,
            disabled = false,
        )
    }

    // ---- Channels ----------------------------------------------------------------------

    suspend fun channel(url: String): ChannelDetails = io {
        val info = ChannelInfo.getInfo(yt, url)
        ChannelDetails(
            url = info.url,
            name = info.name.orEmpty(),
            avatar = info.avatars.best(176),
            banner = info.banners.best(400),
            subscriberCount = info.subscriberCount,
            description = info.description,
            verified = info.isVerified,
            tabs = info.tabs.mapNotNull { tab ->
                val name = tab.contentFilters.firstOrNull() ?: return@mapNotNull null
                ChannelTab(name, tab)
            },
        )
    }

    suspend fun channelTab(tab: ChannelTab): ItemPage<FeedItem> = io {
        val handler = tab.handler as ListLinkHandler
        val info = ChannelTabInfo.getInfo(yt, handler)
        ItemPage(info.relatedItems.toFeedItems(), info.nextPage.validOrNull()?.let { TabCursor(handler, it) })
    }

    suspend fun channelTabMore(cursor: Any): ItemPage<FeedItem> = io {
        val c = cursor as TabCursor
        val page = ChannelTabInfo.getMoreItems(yt, c.handler, c.page)
        ItemPage(page.items.toFeedItems(), page.nextPageOrNull()?.let { TabCursor(c.handler, it) })
    }

    /** Latest uploads of the given channels, newest first. Calls [onChannel] as each channel arrives. */
    suspend fun subscriptionFeed(
        channels: List<ChannelItem>,
        onChannel: (suspend (ChannelItem, List<VideoItem>) -> Unit)? = null,
    ): List<VideoItem> = coroutineScope {
        val gate = Semaphore(12)
        channels.map { ch ->
            async {
                gate.withPermit {
                    // One slow channel must not hold up the whole feed.
                    val videos = withTimeoutOrNull(10_000) { runCatching { channelFeed(ch) }.getOrNull() }.orEmpty()
                    onChannel?.invoke(ch, videos)
                    videos
                }
            }
        }.awaitAll().flatten().sortedByDescending { it.uploadedAt ?: 0L }
    }

    /** Latest uploads of one channel (YouTube's RSS feed for it: one small request). */
    suspend fun channelFeed(ch: ChannelItem): List<VideoItem> = runInterruptible(Dispatchers.IO) {
        FeedInfo.getInfo(yt, ch.url).relatedItems.map {
            it.toVideoItem().copy(
                channelName = it.uploaderName ?: ch.name,
                channelUrl = it.uploaderUrl ?: ch.url,
                channelAvatar = ch.avatar,
            )
        }
    }

    // ---- Playlists ---------------------------------------------------------------------

    suspend fun playlist(url: String): PlaylistDetails = io {
        val info = PlaylistInfo.getInfo(yt, url)
        PlaylistDetails(
            url = info.url,
            title = info.name.orEmpty(),
            uploaderName = info.uploaderName,
            thumbnail = info.thumbnails.best(),
            videoCount = info.streamCount,
            firstPage = ItemPage(
                info.relatedItems.map { it.toVideoItem() },
                info.nextPage.validOrNull()?.let { PlaylistCursor(info.url, it) },
            ),
        )
    }

    suspend fun playlistMore(cursor: Any): ItemPage<FeedItem> = io {
        val c = cursor as PlaylistCursor
        val page = PlaylistInfo.getMoreItems(yt, c.url, c.page)
        ItemPage(page.items.map { it.toVideoItem() }, page.nextPageOrNull()?.let { PlaylistCursor(c.url, it) })
    }

    // ---- helpers -----------------------------------------------------------------------

    private class KioskCursor(val url: String, val page: Page)
    private class MixCursor(val parts: List<KioskCursor>)
    private class SearchCursor(val handler: SearchQueryHandler, val page: Page)
    private class TabCursor(val handler: ListLinkHandler, val page: Page)
    private class PlaylistCursor(val url: String, val page: Page)
    private class CommentsCursor(val url: String, val page: Page)

    private fun <T : InfoItem> InfoItemsPage<T>.nextPageOrNull(): Page? =
        if (hasNextPage()) nextPage else null

    private fun Page?.validOrNull(): Page? = this?.takeIf { Page.isValid(it) }

    private fun CommentsInfoItem.toComment(videoUrl: String) = CommentItem(
        author = uploaderName.orEmpty(),
        authorAvatar = uploaderAvatars.best(88),
        text = commentText?.let { d ->
            if (d.type() == Description.Type.HTML) {
                HtmlCompat.fromHtml(d.content(), HtmlCompat.FROM_HTML_MODE_COMPACT).toString().trim()
            } else {
                d.content()
            }
        }.orEmpty(),
        likes = textualLikeCount?.takeIf { it.isNotBlank() }
            ?: likeCount.takeIf { it > 0 }?.toString(),
        published = textualUploadDate,
        replyCount = replyCount,
        pinned = isPinned,
        hearted = isHeartedByUploader,
        replies = replies.validOrNull()?.takeIf { replyCount > 0 }?.let { CommentsCursor(videoUrl, it) },
        id = commentId,
        isCreator = runCatching { isChannelOwner }.getOrDefault(false),
        verified = runCatching { isUploaderVerified }.getOrDefault(false),
    )

    private companion object {
        val TRENDING_PARTS = listOf(Kiosk.Music, Kiosk.Gaming, Kiosk.Movies, Kiosk.Podcasts)
    }

    private suspend fun <T> io(block: suspend () -> T): T = withContext(Dispatchers.IO) { block() }

    private fun <T> interleave(lists: List<List<T>>): List<T> {
        val out = ArrayList<T>()
        val max = lists.maxOfOrNull { it.size } ?: 0
        for (i in 0 until max) lists.forEach { l -> l.getOrNull(i)?.let(out::add) }
        return out
    }
}
