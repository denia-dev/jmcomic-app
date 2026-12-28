package com.denia.jmreader

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** Home-channel ranking board （日榜/周榜/月榜） — the Android port of the
 *  iOS build-87 RankingView. Data comes from JmApi.ranking
 *  (categories/filter with the period encoded in `o`), re-fetched from
 *  the API on every period switch — never a local re-sort. The list
 *  payload carries no view/like counts, so each row's numbers are
 *  filled in from album details in small batches. */
@Composable
fun RankingContent(router: Router) {
    val periods = listOf("日榜" to "mv_t", "周榜" to "mv_w", "月榜" to "mv_m")
    var periodIdx by remember { mutableIntStateOf(HomeUiState.rankingPeriod) } // 周榜 default, like iOS
    var items by remember { mutableStateOf<List<JmApi.Album>>(emptyList()) }
    var page by remember { mutableIntStateOf(0) }
    var total by remember { mutableIntStateOf(Int.MAX_VALUE) }
    var loading by remember { mutableStateOf(true) }
    var reachedEnd by remember { mutableStateOf(false) }
    var loadFailed by remember { mutableStateOf(false) }
    var stats by remember { mutableStateOf<Map<String, Pair<String, String>>>(emptyMap()) }
    val statsInFlight = remember { mutableSetOf<String>() }
    var generation by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val listState = HomeUiState.rankingListState
    val tagRev = BlockTags.revision

    fun prefetchStats(fresh: List<JmApi.Album>) {
        val wanted = fresh.map { it.id }.filter { !stats.containsKey(it) && !statsInFlight.contains(it) }
        if (wanted.isEmpty()) return
        statsInFlight.addAll(wanted)
        scope.launch {
            for (chunk in wanted.chunked(3)) {
                val results = coroutineScope {
                    chunk.map { id ->
                        async {
                            try {
                                val d = JmApi.album(id, preferSingleHost = true)
                                id to (d.optString("total_views") to d.optString("likes"))
                            } catch (e: Exception) { null }
                        }
                    }.awaitAll()
                }
                val add = results.filterNotNull().toMap()
                if (add.isNotEmpty()) stats = stats + add
            }
            statsInFlight.removeAll(wanted.toSet())
        }
    }

    suspend fun loadMore(gen: Int) {
        if (loading || reachedEnd) return
        if (items.isNotEmpty() && items.size >= total) { reachedEnd = true; return }
        loading = true
        try {
            // Every fetched page passes the block gate BEFORE it is
            // published (see BlockTags.gatedVisible). A page the gate
            // empties entirely keeps paging within this call —
            // bounded, like the iOS loader.
            var hops = 0
            while (hops < 10) {
                hops++
                val res = JmApi.ranking(periods[periodIdx].second, page + 1)
                if (gen != generation) return
                total = res.total
                if (res.items.isEmpty()) { reachedEnd = true; return }
                page += 1
                val known = items.map { it.id }.toSet()
                val fresh = res.items.filter { !known.contains(it.id) }
                val gated = BlockTags.gatedVisible(fresh)
                if (gen != generation) return
                items = items + gated
                prefetchStats(gated)
                if (gated.isNotEmpty()) return
                if (items.isNotEmpty() && items.size >= total) { reachedEnd = true; return }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (gen != generation) return
            if (items.isEmpty()) loadFailed = true
            reachedEnd = true
        } finally {
            if (gen == generation) loading = false
        }
    }

    fun reload() {
        generation++
        val gen = generation
        page = 0
        total = Int.MAX_VALUE
        reachedEnd = false
        loadFailed = false
        items = emptyList()
        loading = false
        scope.launch { loadMore(gen) }
    }

    LaunchedEffect(periodIdx) { reload() }
    LaunchedEffect(items) { BlockTags.prefetch(scope, items) }

    val shouldLoadMore by remember {
        derivedStateOf {
            val info = listState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            !loading && !reachedEnd && items.isNotEmpty() && last >= items.size - 6
        }
    }
    LaunchedEffect(shouldLoadMore) { if (shouldLoadMore) loadMore(generation) }

    // Board positions are the API's own order; blocked albums are hidden
    // by the usual filter and their numbers simply skip.
    val rows = remember(items, tagRev) {
        items.mapIndexed { i, a -> (i + 1) to a }.filter { !BlockTags.isBlocked(it.second) }
    }

    Column(Modifier.fillMaxSize()) {
        OptionChipRow(periods.map { it.first }, periodIdx) { periodIdx = it; HomeUiState.rankingPeriod = it }
        when {
            loading && items.isEmpty() -> LoadingBox()
            loadFailed && items.isEmpty() -> ErrorText("加载失败") { reload() }
            items.isEmpty() && !loading -> Column(
                Modifier.fillMaxWidth().padding(top = 48.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("暂时没内容", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
                TextButton(onClick = { reload() }) { Text("重试", color = Pink) }
            }
            else -> LazyColumn(state = listState, contentPadding = PaddingValues(bottom = 20.dp)) {
                items(rows, key = { it.second.id }) { (rank, album) ->
                    RankingRow(rank, album, stats[album.id], router)
                }
                if (loading) item {
                    Box(Modifier.fillMaxWidth().padding(14.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = Pink)
                    }
                }
            }
        }
    }
}

@Composable
private fun RankingRow(rank: Int, album: JmApi.Album, stat: Pair<String, String>?, router: Router) {
    Column {
        Row(
            Modifier.fillMaxWidth().clickable { router.push(DetailDest(album.id)) }
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("$rank", fontSize = 15.sp, fontWeight = FontWeight.Bold,
                color = if (rank <= 3) Pink else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.width(30.dp))
            CoverImage(album.id, Modifier.width(45.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(album.name, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (album.author.isNotEmpty()) {
                    Text(album.author, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (stat != null) {
                    Text("浏览 ${stat.first} · 点赞 ${stat.second}", fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else if (album.categoryTitle.isNotEmpty()) {
                    Text(album.categoryTitle, fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        HorizontalDivider(modifier = Modifier.padding(start = 58.dp), thickness = 0.5.dp)
    }
}
