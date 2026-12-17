package com.imad.itube.ui.library

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.PlaylistPlay
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.filled.CastConnected
import androidx.compose.material.icons.outlined.AccountCircle
import androidx.compose.material.icons.outlined.Cast
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.ManageAccounts
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.SmartDisplay
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.SwitchAccount
import androidx.compose.material.icons.outlined.ThumbUp
import androidx.compose.material.icons.outlined.WatchLater
import androidx.compose.material.icons.outlined.WorkspacePremium
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.imad.itube.AppContainer
import com.imad.itube.account.Account
import com.imad.itube.appContainer
import com.imad.itube.data.model.FeedItem
import com.imad.itube.data.model.ItemPage
import com.imad.itube.data.model.PlaylistItem
import com.imad.itube.data.model.VideoItem
import com.imad.itube.ui.brand.ImadLabs
import com.imad.itube.ui.components.Avatar
import com.imad.itube.ui.components.BackTopBar
import com.imad.itube.ui.components.EmptyBox
import com.imad.itube.ui.components.ErrorBox
import com.imad.itube.ui.components.HiResImage
import com.imad.itube.ui.components.LoadingBox
import com.imad.itube.ui.components.LocalAppActions
import com.imad.itube.ui.components.Paged
import com.imad.itube.ui.components.PillButton
import com.imad.itube.ui.components.PlaylistRow
import com.imad.itube.ui.components.ScreenScaffold
import com.imad.itube.ui.components.Thumbnail
import com.imad.itube.ui.components.VideoRow
import com.imad.itube.ui.theme.Yt
import com.imad.itube.videoIdOf
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** The three lists every account has. [browseId] is where YouTube keeps the account's copy. */
enum class VideoList(val title: String, val browseId: String, val playlistId: String?) {
    History("History", "FEhistory", null),
    WatchLater("Watch later", "VLWL", "WL"),
    Liked("Liked videos", "VLLL", "LL"),
}

/** Videos saved in iTube first, then the account's own, without repeats. */
private fun merge(local: List<VideoItem>, remote: List<VideoItem>): List<VideoItem> =
    (local + remote).distinctBy { videoIdOf(it.url) ?: it.url }

/** What the "You" page shows from the signed-in account: recent history and playlists. */
class YouViewModel(private val container: AppContainer) : ViewModel() {
    data class State(
        val history: List<VideoItem> = emptyList(),
        val playlists: List<PlaylistItem> = emptyList(),
        val loading: Boolean = false,
    )

    private val _state = MutableStateFlow(State())
    val state = _state.asStateFlow()
    private var loadedFor: String? = null
    private var loadedAt = 0L

    /** Loads once per account, and again when the page is opened after a couple of minutes. */
    fun load(account: Account?) {
        val key = account?.cookies
        val stale = System.currentTimeMillis() - loadedAt > 2 * 60_000
        if (key == loadedFor && !stale) return
        loadedFor = key
        loadedAt = System.currentTimeMillis()
        if (account == null) {
            _state.value = State()
            return
        }
        _state.update { it.copy(loading = true) }
        viewModelScope.launch {
            val history = async { runCatching { container.account.list(VideoList.History.browseId).items } }
            val playlists = async { runCatching { container.account.playlists().items } }
            _state.value = State(
                history = history.await().getOrNull() ?: _state.value.history,
                playlists = playlists.await().getOrNull() ?: _state.value.playlists,
                loading = false,
            )
        }
    }
}

/** The "You" tab, laid out like YouTube's own: your channel, History, Playlists, then the rest. */
@Composable
fun LibraryScreen(
    onOpenList: (VideoList) -> Unit,
    onOpenPlaylists: () -> Unit,
    onOpenDownloads: () -> Unit,
    onOpenSettings: () -> Unit,
    onSignIn: () -> Unit,
) {
    val context = LocalContext.current
    val container = context.appContainer
    val actions = LocalAppActions.current
    val data by container.library.data.collectAsState()
    val account by container.accountStore.account.collectAsState()
    val downloads by container.downloadStore.items.collectAsState()
    val vm: YouViewModel = viewModel { YouViewModel(container) }
    val remote by vm.state.collectAsState()
    var showBenefits by remember { mutableStateOf(false) }

    LaunchedEffect(account) {
        vm.load(account)
        // Accounts signed in before this version don't know their channel yet.
        if (account != null && account?.channelId == null) container.refreshProfile()
    }

    val a = account
    val channelUrl = a?.channelId?.let { "https://www.youtube.com/channel/$it" }
    val history = merge(data.history, remote.history).take(20)
    val playlists = playlistTiles(data.watchLater, data.liked, remote.playlists, signedIn = a != null)

    ScreenScaffold(topBar = { YouTopBar(onOpenSettings) }) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(bottom = 24.dp)) {
            item(key = "header") {
                if (a != null) {
                    AccountHeader(a, channelUrl, onSignIn)
                } else {
                    SignedOutHeader(onSignIn)
                }
            }

            item(key = "history-title") { SectionHeader("History") { onOpenList(VideoList.History) } }
            item(key = "history") {
                when {
                    history.isNotEmpty() -> LazyRow(
                        contentPadding = PaddingValues(horizontal = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        items(history, key = { it.url }) { v -> HistoryTile(v) }
                    }
                    remote.loading -> SmallSpinner()
                    else -> Hint("Videos you watch will show up here")
                }
            }

            item(key = "playlists-title") { SectionHeader("Playlists", onOpenPlaylists) }
            item(key = "playlists") {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    items(playlists, key = { it.url }) { p -> PlaylistTile(p) }
                }
            }

            item(key = "divider1") { HorizontalDivider(Modifier.padding(top = 16.dp, bottom = 4.dp), color = Yt.colors.divider) }
            if (channelUrl != null) {
                item(key = "your-videos") { MenuRow(Icons.Outlined.SmartDisplay, "Your videos") { actions.openChannel(channelUrl) } }
            }
            item(key = "downloads") {
                val subtitle = downloads.size.takeIf { it > 0 }?.let { if (it == 1) "1 video" else "$it videos" }
                MenuRow(Icons.Outlined.Download, "Downloads", subtitle, onOpenDownloads)
            }
            item(key = "premium") { MenuRow(Icons.Outlined.WorkspacePremium, "Your Premium benefits") { showBenefits = true } }
            item(key = "divider2") { HorizontalDivider(Modifier.padding(vertical = 4.dp), color = Yt.colors.divider) }
            item(key = "settings") { MenuRow(Icons.Outlined.Settings, "Settings", null, onOpenSettings) }
            item(key = "help") {
                MenuRow(Icons.AutoMirrored.Outlined.HelpOutline, "Help & feedback") {
                    runCatching {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(ImadLabs.TELEGRAM_URL)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                }
            }
        }
    }

    if (showBenefits) PremiumBenefitsDialog { showBenefits = false }
}

/** Watch later and Liked videos first (with whichever count is bigger), then the account's playlists. */
private fun playlistTiles(
    watchLater: List<VideoItem>,
    liked: List<VideoItem>,
    remote: List<PlaylistItem>,
    signedIn: Boolean,
): List<PlaylistItem> {
    fun own(id: String, title: String, local: List<VideoItem>): PlaylistItem {
        val r = remote.firstOrNull { it.url.endsWith("list=$id") }
        val count = maxOf(local.size.toLong(), r?.videoCount ?: -1)
        return PlaylistItem(
            url = "https://www.youtube.com/playlist?list=$id",
            title = title,
            thumbnail = local.firstOrNull()?.thumbnail ?: r?.thumbnail,
            uploaderName = if (signedIn) "Private" else "On this phone",
            videoCount = count,
        )
    }
    val fixed = listOf(own("LL", "Liked videos", liked), own("WL", "Watch later", watchLater))
    return fixed + remote.filterNot { p -> p.url.endsWith("list=WL") || p.url.endsWith("list=LL") }
}

@Composable
private fun YouTopBar(onOpenSettings: () -> Unit) {
    val actions = LocalAppActions.current
    val container = LocalContext.current.appContainer
    val casting by container.cast.connected.collectAsState()
    Row(
        Modifier
            .fillMaxWidth()
            .background(Yt.colors.background)
            .statusBarsPadding()
            .height(48.dp)
            .padding(end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Spacer(Modifier.weight(1f))
        IconButton(onClick = actions.openCast) {
            Icon(if (casting) Icons.Filled.CastConnected else Icons.Outlined.Cast, contentDescription = "Cast")
        }
        IconButton(onClick = actions.openSearch) { Icon(Icons.Outlined.Search, contentDescription = "Search") }
        IconButton(onClick = onOpenSettings) { Icon(Icons.Outlined.Settings, contentDescription = "Settings") }
    }
}

@Composable
private fun AccountHeader(a: Account, channelUrl: String?, onSignIn: () -> Unit) {
    val context = LocalContext.current
    val container = context.appContainer
    val actions = LocalAppActions.current
    val scope = rememberCoroutineScope()
    var syncing by remember { mutableStateOf(false) }

    Row(Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Avatar(a.avatar, 72.dp, name = a.name ?: "Y")
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(
                a.name ?: "You",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                Modifier
                    .padding(top = 2.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .clickable(enabled = channelUrl != null) { channelUrl?.let(actions.openChannel) },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val handle = a.handle?.takeIf { it.isNotBlank() }
                if (handle != null) {
                    Text(
                        "$handle · ",
                        style = MaterialTheme.typography.bodySmall,
                        color = Yt.colors.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
                Text(
                    if (channelUrl != null) "View channel" else "Signed in with Google",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (channelUrl != null) Yt.colors.textPrimary else Yt.colors.textSecondary,
                    maxLines = 1,
                )
                if (channelUrl != null) {
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, Modifier.size(16.dp))
                }
            }
        }
    }

    LazyRow(
        contentPadding = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.padding(bottom = 16.dp),
    ) {
        item { ActionChip(Icons.Outlined.SwitchAccount, "Switch account", onSignIn) }
        item {
            ActionChip(Icons.Outlined.ManageAccounts, "Google Account") {
                runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://myaccount.google.com/")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }
        }
        if (channelUrl != null) {
            item { ActionChip(Icons.Outlined.Share, "Share channel") { actions.share(a.name ?: "My channel", channelUrl) } }
        }
        item {
            ActionChip(Icons.Outlined.Sync, if (syncing) "Syncing…" else "Sync subscriptions") {
                if (syncing) return@ActionChip
                syncing = true
                scope.launch {
                    val r = container.syncSubscriptions()
                    syncing = false
                    actions.toast(r.fold({ "Synced $it subscriptions" }, { "Couldn't sync: ${it.message}" }))
                }
            }
        }
        item {
            ActionChip(Icons.AutoMirrored.Outlined.Logout, "Sign out") {
                container.signOut()
                actions.toast("Signed out")
            }
        }
    }
}

@Composable
private fun SignedOutHeader(onSignIn: () -> Unit) {
    Row(Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(72.dp).clip(CircleShape).background(Yt.colors.chip),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Outlined.AccountCircle, null, Modifier.size(56.dp), tint = Yt.colors.textSecondary)
        }
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text("You", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Text(
                "Sign in to see your channel, playlists and history",
                style = MaterialTheme.typography.bodySmall,
                color = Yt.colors.textSecondary,
            )
        }
    }
    PillButton("Sign in", modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp).fillMaxWidth()) { onSignIn() }
}

/** The grey pill buttons under the channel name ("Switch account", "Google Account", …). */
@Composable
private fun ActionChip(icon: ImageVector, label: String, onClick: () -> Unit) {
    Row(
        Modifier
            .height(32.dp)
            .clip(RoundedCornerShape(50))
            .background(Yt.colors.chip)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(icon, null, Modifier.size(18.dp))
        Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1)
    }
}

@Composable
private fun SectionHeader(title: String, onViewAll: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
        Text(
            "View all",
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .border(1.dp, Yt.colors.divider, RoundedCornerShape(50))
                .clickable(onClick = onViewAll)
                .padding(horizontal = 12.dp, vertical = 6.dp),
        )
    }
}

@Composable
private fun Hint(text: String) {
    Text(
        text,
        color = Yt.colors.textSecondary,
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
}

@Composable
private fun SmallSpinner() {
    Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
    }
}

@Composable
private fun HistoryTile(v: VideoItem) {
    val actions = LocalAppActions.current
    Column(
        Modifier
            .width(160.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable { actions.openVideo(v) }
            .padding(4.dp),
    ) {
        Thumbnail(v.thumbnail, v.duration, v.isLive, Modifier.fillMaxWidth(), rounded = true)
        Text(
            v.title,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 6.dp),
        )
        Text(v.channelName.orEmpty(), style = MaterialTheme.typography.bodySmall, color = Yt.colors.textSecondary, maxLines = 1)
    }
}

/** A playlist with YouTube's stacked-card look and the video count in the corner. */
@Composable
private fun PlaylistTile(p: PlaylistItem) {
    val actions = LocalAppActions.current
    Column(
        Modifier
            .width(160.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable { actions.openPlaylist(p.url) }
            .padding(4.dp),
    ) {
        PlaylistThumb(p, Modifier.fillMaxWidth())
        Text(
            p.title,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 6.dp),
        )
        if (!p.uploaderName.isNullOrBlank()) {
            Text(p.uploaderName, style = MaterialTheme.typography.bodySmall, color = Yt.colors.textSecondary, maxLines = 1)
        }
    }
}

@Composable
private fun PlaylistThumb(p: PlaylistItem, modifier: Modifier) {
    Column(modifier) {
        // The two "cards behind" the cover, like the official app.
        Box(
            Modifier.padding(horizontal = 16.dp).fillMaxWidth().height(3.dp)
                .clip(RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp)).background(Yt.colors.textSecondary.copy(alpha = 0.35f)),
        )
        Spacer(Modifier.height(1.dp))
        Box(
            Modifier.padding(horizontal = 8.dp).fillMaxWidth().height(3.dp)
                .clip(RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp)).background(Yt.colors.textSecondary.copy(alpha = 0.6f)),
        )
        Spacer(Modifier.height(1.dp))
        Box(
            Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(8.dp)).background(Yt.colors.chip),
        ) {
            if (p.thumbnail != null) {
                HiResImage(p.thumbnail, Modifier.matchParentSize())
            } else {
                Icon(
                    Icons.AutoMirrored.Filled.PlaylistPlay, null,
                    Modifier.align(Alignment.Center).size(32.dp),
                    tint = Yt.colors.textSecondary,
                )
            }
            Row(
                Modifier
                    .align(Alignment.BottomEnd)
                    .padding(6.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(Color.Black.copy(alpha = 0.8f))
                    .padding(horizontal = 4.dp, vertical = 1.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Icon(Icons.AutoMirrored.Filled.PlaylistPlay, null, tint = Color.White, modifier = Modifier.size(14.dp))
                if (p.videoCount >= 0) Text("${p.videoCount}", color = Color.White, fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun MenuRow(icon: ImageVector, title: String, subtitle: String? = null, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null)
        Spacer(Modifier.width(24.dp))
        Column {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = Yt.colors.textSecondary)
        }
    }
}

@Composable
private fun PremiumBenefitsDialog(onDismiss: () -> Unit) {
    val benefits = listOf(
        "Ad-free" to "Watch without ads, on every video",
        "Background play" to "Keep listening with the screen off or in other apps",
        "Downloads" to "Save videos and playlists to watch offline",
        "Picture-in-picture" to "Keep watching in a small window",
        "Skip sponsors" to "SponsorBlock jumps over sponsored segments",
        "Dislike counts" to "See dislikes again with Return YouTube Dislike",
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Yt.colors.background,
        icon = { Icon(Icons.Outlined.WorkspacePremium, null) },
        title = { Text("Your Premium benefits") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Included free in iTube", color = Yt.colors.textSecondary, style = MaterialTheme.typography.bodyMedium)
                benefits.forEach { (title, body) ->
                    Column {
                        Text(title, style = MaterialTheme.typography.titleSmall)
                        Text(body, style = MaterialTheme.typography.bodySmall, color = Yt.colors.textSecondary)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Got it") } },
    )
}

/** Pages through one of the account's lists (history, Watch later, Liked videos). */
class AccountListViewModel(container: AppContainer, browseId: String) : ViewModel() {
    private val account = container.account
    val paged = Paged(
        viewModelScope,
        first = { account.list(browseId).let { ItemPage<FeedItem>(it.items, it.next) } },
        more = { cursor -> account.list("", cursor as String).let { ItemPage<FeedItem>(it.items, it.next) } },
    ).also { it.load() }
}

/** History, Watch later or Liked videos: what was saved in iTube plus the account's own list. */
@Composable
fun VideoListScreen(list: VideoList, onBack: () -> Unit) {
    val container = LocalContext.current.appContainer
    val data by container.library.data.collectAsState()
    val account by container.accountStore.account.collectAsState()
    val local = when (list) {
        VideoList.History -> data.history
        VideoList.WatchLater -> data.watchLater
        VideoList.Liked -> data.liked
    }
    val vm: AccountListViewModel? = if (account != null) {
        viewModel(key = "account-list:${list.name}") { AccountListViewModel(container, list.browseId) }
    } else {
        null
    }
    val remoteState = vm?.paged?.state?.collectAsState()?.value
    // Items removed here disappear at once, even before YouTube's copy of the list updates.
    var removed by remember(list) { mutableStateOf(emptySet<String>()) }
    val videos = merge(local, remoteState?.items.orEmpty().filterIsInstance<VideoItem>()).filterNot { it.url in removed }
    val listState = rememberLazyListState()
    LoadMoreEffect(listState, remoteState?.next != null) { vm?.paged?.loadMore() }

    ScreenScaffold(
        topBar = {
            BackTopBar(list.title, onBack) {
                if (list == VideoList.History && data.history.isNotEmpty()) {
                    Text(
                        "Clear all",
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.clip(CircleShape).clickable { container.library.clearHistory() }.padding(12.dp),
                    )
                }
            }
        },
    ) { padding ->
        when {
            videos.isEmpty() && remoteState?.loading == true -> LoadingBox(Modifier.padding(padding))
            videos.isEmpty() && remoteState?.error != null ->
                ErrorBox(remoteState.error, onRetry = { vm?.paged?.load() }, modifier = Modifier.padding(padding))
            videos.isEmpty() -> EmptyBox("No videos yet", modifier = Modifier.padding(padding))
            else -> LazyColumn(
                Modifier.fillMaxSize().padding(padding),
                state = listState,
                contentPadding = PaddingValues(bottom = 16.dp),
            ) {
                if (list != VideoList.History) {
                    item(key = "header") { ListHeader(list.title, account?.name, videos) }
                }
                items(videos, key = { it.url }) { v ->
                    val extra: List<Pair<String, () -> Unit>> = when (list) {
                        VideoList.History -> if (data.history.any { it.url == v.url }) {
                            listOf("Remove from watch history" to { container.library.removeFromHistory(v.url) })
                        } else {
                            emptyList()
                        }
                        VideoList.Liked -> listOf(
                            "Remove from Liked videos" to {
                                removed = removed + v.url
                                if (data.liked.any { it.url == v.url }) container.library.toggleLiked(v)
                                videoIdOf(v.url)?.let { id ->
                                    container.appScope.launch {
                                        runCatching { container.account.rate(id, com.imad.itube.account.Rating.None) }
                                    }
                                }
                            },
                        )
                        VideoList.WatchLater -> listOf(
                            "Remove from Watch later" to {
                                removed = removed + v.url
                                container.removeFromWatchLater(v)
                            },
                        )
                    }
                    VideoRow(v, extra)
                }
                if (remoteState?.loadingMore == true) item(key = "more") { SmallSpinner() }
            }
        }
    }
}

/** All of the account's playlists, like youtube.com/feed/playlists. */
class PlaylistsViewModel(container: AppContainer) : ViewModel() {
    private val account = container.account
    val paged = Paged(
        viewModelScope,
        first = { account.playlists().let { ItemPage<FeedItem>(it.items, it.next) } },
        more = { cursor -> account.playlists(cursor as String).let { ItemPage<FeedItem>(it.items, it.next) } },
    ).also { it.load() }
}

@Composable
fun PlaylistsScreen(onBack: () -> Unit) {
    val container = LocalContext.current.appContainer
    val data by container.library.data.collectAsState()
    val account by container.accountStore.account.collectAsState()
    val vm: PlaylistsViewModel? = if (account != null) viewModel { PlaylistsViewModel(container) } else null
    val state = vm?.paged?.state?.collectAsState()?.value
    val playlists = playlistTiles(
        data.watchLater,
        data.liked,
        state?.items.orEmpty().filterIsInstance<PlaylistItem>(),
        signedIn = account != null,
    )
    val listState = rememberLazyListState()
    LoadMoreEffect(listState, state?.next != null) { vm?.paged?.loadMore() }

    ScreenScaffold(topBar = { BackTopBar("Playlists", onBack) }) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding), state = listState, contentPadding = PaddingValues(vertical = 8.dp)) {
            items(playlists, key = { it.url }) { p -> PlaylistRow(p) }
            if (state?.loading == true || state?.loadingMore == true) item(key = "more") { SmallSpinner() }
            if (state?.error != null) {
                item(key = "error") { Hint("Couldn't load your playlists: ${state.error}") }
            }
        }
    }
}

@Composable
private fun ListHeader(title: String, owner: String?, videos: List<VideoItem>) {
    val actions = LocalAppActions.current
    Column(Modifier.padding(12.dp)) {
        Thumbnail(videos.firstOrNull()?.thumbnail, 0, false, Modifier.fillMaxWidth(), rounded = true)
        Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 12.dp))
        Text(
            listOfNotNull(owner, if (videos.size == 1) "1 video" else "${videos.size} videos", "Private").joinToString(" · "),
            style = MaterialTheme.typography.bodySmall,
            color = Yt.colors.textSecondary,
        )
        Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PillButton("Play all", Modifier.weight(1f)) { actions.playQueue(videos, 0, title) }
            PillButton("Shuffle", Modifier.weight(1f), inverted = false) { actions.playQueue(videos.shuffled(), 0, title) }
        }
    }
}

/** Calls [onLoadMore] when the list is scrolled near its end. */
@Composable
private fun LoadMoreEffect(listState: LazyListState, hasMore: Boolean, onLoadMore: () -> Unit) {
    val nearEnd by remember(listState) {
        derivedStateOf {
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            info.totalItemsCount > 0 && last >= info.totalItemsCount - 4
        }
    }
    LaunchedEffect(nearEnd, hasMore) { if (nearEnd && hasMore) onLoadMore() }
}
