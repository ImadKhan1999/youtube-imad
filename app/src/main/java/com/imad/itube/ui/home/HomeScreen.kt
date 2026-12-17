package com.imad.itube.ui.home

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.imad.itube.AppContainer
import com.imad.itube.appContainer
import com.imad.itube.data.Kiosk
import com.imad.itube.ui.components.ChipRow
import com.imad.itube.ui.components.FeedList
import com.imad.itube.ui.components.Paged
import com.imad.itube.ui.components.ScreenScaffold
import com.imad.itube.ui.components.YtTopBar

class HomeViewModel(container: AppContainer) : ViewModel() {
    private val repo = container.repository

    /** "All" first, then one tab per category. */
    val chips: List<String> = listOf("All") + Kiosk.entries.filter { it != Kiosk.Trending }.map { it.title }

    private val home = HomeFeed(container)

    private val feeds: List<Paged> = buildList {
        // "All": your recommendations when signed in, otherwise a mix of categories and your
        // subscriptions. Each reload puts videos you haven't just seen first (see HomeFeed).
        add(Paged(viewModelScope, first = home::first, more = home::more))
        Kiosk.entries.filter { it != Kiosk.Trending }.forEach { k ->
            add(Paged(viewModelScope, first = { repo.kiosk(k) }, more = { repo.kioskMore(it) }))
        }
    }

    fun feed(index: Int): Paged = feeds[index]
}

@Composable
fun HomeScreen() {
    val container = LocalContext.current.appContainer
    val vm: HomeViewModel = viewModel { HomeViewModel(container) }
    var selected by rememberSaveable { mutableIntStateOf(0) }
    val paged = vm.feed(selected)
    val state by paged.state.collectAsState()
    val listState = rememberLazyListState()
    LaunchedEffect(selected) {
        paged.ensureLoaded()
        listState.scrollToItem(0)
    }

    ScreenScaffold(topBar = { YtTopBar() }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            FeedList(
                state = state,
                onLoadMore = paged::loadMore,
                onRefresh = { paged.load(refresh = true) },
                onRetry = { paged.load() },
                listState = listState,
                header = {
                    item(key = "chips") {
                        ChipRow(vm.chips, selected, onSelect = { selected = it })
                    }
                },
            )
        }
    }
}
