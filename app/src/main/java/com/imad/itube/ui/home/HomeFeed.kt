package com.imad.itube.ui.home

import android.content.Context
import com.imad.itube.AppContainer
import com.imad.itube.data.model.FeedItem
import com.imad.itube.data.model.ItemPage
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/**
 * The "All" home feed. Every load (first open, pull to refresh, next app start) puts videos the
 * last loads didn't show first, so a reload brings a fresh set instead of the same list:
 *
 * - Signed in: two pages of your YouTube recommendations, unseen ones first, lightly shuffled
 *   so YouTube's ranking is kept roughly but the top of the feed changes.
 * - Signed out: a large pool (two pages of every category chart plus recent uploads from a
 *   random set of your subscriptions), shuffled, unseen first, served 30 at a time so the
 *   feed also scrolls on instead of ending after one page.
 */
class HomeFeed(private val container: AppContainer) {
    private val repo = container.repository
    private val account = container.account
    private val prefs = container.app.getSharedPreferences("home_feed", Context.MODE_PRIVATE)

    /** URLs the home feed has shown recently, oldest first. Kept across app starts. */
    private val seen: LinkedHashSet<String> = LinkedHashSet(
        prefs.getString(KEY_SEEN, null).orEmpty().split('\n').filter { it.isNotBlank() },
    )

    /** What is left of the signed-out pool, handed out by [more]. */
    private class PoolCursor(val rest: List<FeedItem>)

    suspend fun first(): ItemPage<FeedItem> {
        if (account.isSignedIn) personal()?.let { return it }
        return mixed()
    }

    suspend fun more(cursor: Any): ItemPage<FeedItem> = when (cursor) {
        is PoolCursor -> servePool(cursor.rest)
        is String -> {
            val page = account.home(cursor)
            val items = freshFirst(page.items, keepRank = true)
            remember(items)
            ItemPage(items, page.next)
        }
        else -> ItemPage(emptyList())
    }

    private suspend fun personal(): ItemPage<FeedItem>? {
        val p1 = runCatching { account.home() }.getOrNull()?.takeIf { it.items.isNotEmpty() } ?: return null
        val p2 = (p1.next as? String)?.let { token -> runCatching { account.home(token) }.getOrNull() }
        val all = (p1.items + p2?.items.orEmpty()).distinctBy { it.url }
        val items = freshFirst(all, keepRank = true)
        remember(items.take(PAGE))
        return ItemPage(items, if (p2 != null) p2.next else p1.next)
    }

    private suspend fun mixed(): ItemPage<FeedItem> = coroutineScope {
        val subs = container.library.data.value.subscriptions
        val fromSubs = async {
            if (subs.isEmpty()) emptyList()
            else runCatching { repo.subscriptionFeed(subs.shuffled().take(30)) }.getOrDefault(emptyList())
        }
        val pool = repo.homePool()
        // Newest uploads from subscriptions, unseen ones first, then a random few of the rest.
        val subsPick = freshFirst(fromSubs.await().take(60), keepRank = true).take(20)
        val charts = freshFirst(pool.shuffled(), keepRank = false)
        servePool(interleave(subsPick, charts).distinctBy { it.url })
    }

    private fun servePool(items: List<FeedItem>): ItemPage<FeedItem> {
        val page = items.take(PAGE)
        val rest = items.drop(PAGE)
        remember(page)
        return ItemPage(page, rest.takeIf { it.isNotEmpty() }?.let(::PoolCursor))
    }

    /**
     * Videos not shown recently come first. With [keepRank] the order is only shuffled within
     * small windows, so a ranked feed stays roughly in YouTube's order.
     */
    private fun <T : FeedItem> freshFirst(items: List<T>, keepRank: Boolean): List<T> {
        val (fresh, old) = synchronized(seen) { items.partition { it.url !in seen } }
        fun List<T>.mixUp() = if (keepRank) chunked(6).flatMap { it.shuffled() } else shuffled()
        return fresh.mixUp() + old.shuffled()
    }

    private fun remember(items: List<FeedItem>) {
        val text = synchronized(seen) {
            items.forEach { seen.remove(it.url); seen.add(it.url) }
            while (seen.size > MAX_SEEN) seen.remove(seen.first())
            seen.joinToString("\n")
        }
        prefs.edit().putString(KEY_SEEN, text).apply()
    }

    private fun <T> interleave(a: List<T>, b: List<T>): List<T> {
        if (a.isEmpty()) return b
        val out = ArrayList<T>(a.size + b.size)
        val ia = a.iterator()
        b.forEachIndexed { i, item ->
            if (i % 2 == 0 && ia.hasNext()) out += ia.next()
            out += item
        }
        ia.forEachRemaining { out += it }
        return out
    }

    private companion object {
        const val PAGE = 30
        const val MAX_SEEN = 500
        const val KEY_SEEN = "seen"
    }
}
