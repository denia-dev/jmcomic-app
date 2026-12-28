package com.denia.jmreader

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Download
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun AlbumCard(album: JmApi.Album, router: Router, modifier: Modifier = Modifier) {
    Column(modifier.clickable { router.push(DetailDest(album.id)) }) {
        CoverImage(album.id, Modifier.fillMaxWidth())
        Text(album.name, maxLines = 2, overflow = TextOverflow.Ellipsis, fontSize = 12.sp, lineHeight = 15.sp,
            modifier = Modifier.padding(top = 4.dp))
        if (album.author.isNotEmpty()) {
            Text(album.author, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 10.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/**
 * Home state that must survive leaving for a detail/reader page: the root
 * swaps the whole tab pager out while the router stack is non-empty, so
 * anything kept in remember{} inside the home tab is destroyed and the
 * user lands back on the default channel at the top of the list. Channel
 * choice, category list, grid scroll positions and already-loaded pages
 * live here instead (process-lifetime, like the router itself).
 */
object HomeUiState {
    /** Selected channel key: "recommend" / "latest" / "random" / "ranking" / category slug. */
    var channelKey by mutableStateOf("recommend")
    var categories by mutableStateOf<List<JmApi.Category>>(emptyList())
    var rankingPeriod by mutableIntStateOf(1)
    val rankingListState = androidx.compose.foundation.lazy.LazyListState()
    val recommendScroll = ScrollState(0)
    var recommendSections by mutableStateOf<List<Pair<String, List<JmApi.Album>>>?>(null)
    var recommendRandoms by mutableStateOf<List<JmApi.Album>>(emptyList())

    class PagedCache(var items: List<JmApi.Album>, var page: Int, var hasMore: Boolean)
    private val gridStates = LinkedHashMap<String, LazyGridState>()
    private val pagedCaches = LinkedHashMap<String, PagedCache>()

    fun gridState(key: String): LazyGridState = gridStates.getOrPut(key) { LazyGridState() }
    fun pagedCache(key: String): PagedCache? = pagedCaches[key]
    fun savePaged(key: String, items: List<JmApi.Album>, page: Int, hasMore: Boolean) {
        if (items.isEmpty()) return
        pagedCaches[key] = PagedCache(items, page, hasMore)
        while (pagedCaches.size > 12) {
            val eldest = pagedCaches.keys.first()
            pagedCaches.remove(eldest); gridStates.remove(eldest)
        }
    }
}

@Composable
fun PagedGrid(loader: suspend (Int) -> List<JmApi.Album>, router: Router, key: Any) {
    val cacheKey = key.toString()
    val cached = remember(key) { HomeUiState.pagedCache(cacheKey) }
    var items by remember(key) { mutableStateOf(cached?.items ?: emptyList()) }
    var page by remember(key) { mutableIntStateOf(cached?.page ?: 0) }
    var loading by remember(key) { mutableStateOf(false) }
    var error by remember(key) { mutableStateOf<String?>(null) }
    var hasMore by remember(key) { mutableStateOf(cached?.hasMore ?: true) }
    val gridState = HomeUiState.gridState(cacheKey)
    LaunchedEffect(items, page, hasMore) { HomeUiState.savePaged(cacheKey, items, page, hasMore) }

    suspend fun load(next: Int) {
        loading = true
        try {
            // Every fetched page passes the block gate BEFORE it is
            // published (see BlockTags.gatedVisible). A page the gate
            // empties entirely must not dead-end the grid, so keep
            // paging within this call — bounded, like the iOS loader.
            var n = next
            var hops = 0
            while (hops < 10) {
                hops++
                // Page 1 used to fail silently/vanish on a transient API error
                // (e.g. the search page's recommendations) — retry it twice.
                var got: List<JmApi.Album>? = null
                var lastErr: Exception? = null
                val attempts = if (n == 1) 3 else 1
                for (a in 1..attempts) {
                    try { got = loader(n); break }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { lastErr = e; if (a < attempts) delay(1500L * a) }
                }
                val result = got ?: throw (lastErr ?: Exception("加载失败"))
                page = n
                if (result.isEmpty()) { hasMore = false; break }
                val gated = BlockTags.gatedVisible(result)
                items = if (n == 1) gated else items + gated
                if (gated.isNotEmpty()) break
                n++
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.message }
        loading = false
    }
    val scope = rememberCoroutineScope()
    val tagRev = BlockTags.revision
    val shown = remember(items, tagRev) { BlockTags.visible(items) }
    LaunchedEffect(key) { if (items.isEmpty()) load(1) }
    LaunchedEffect(items) { BlockTags.prefetch(scope, items) }
    LaunchedEffect(shown.size, items.size) {
        // A whole page filtered away: keep paging so the grid can fill.
        if (shown.isEmpty() && items.isNotEmpty() && hasMore && !loading) load(page + 1)
    }
    val shouldLoadMore by remember {
        derivedStateOf {
            val info = gridState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            hasMore && !loading && shown.isNotEmpty() && last >= shown.size - 6
        }
    }
    LaunchedEffect(shouldLoadMore) { if (shouldLoadMore) load(page + 1) }

    when {
        loading && items.isEmpty() -> LoadingBox()
        error != null && items.isEmpty() -> ErrorText(error!!) { error = null; scope.launch { load(1) } }
        else -> LazyVerticalGrid(GridCells.Fixed(3), state = gridState,
            contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            items(shown, key = { it.id }) { AlbumCard(it, router) }
            if (loading) item(span = { androidx.compose.foundation.lazy.grid.GridItemSpan(3) }) {
                Box(Modifier.fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Pink) }
            }
        }
    }
}

// ---------------- Home ----------------
private data class Channel(val name: String, val slug: String?) // slug null: 推荐 / latest / random

@Composable
fun HomeScreen(router: Router, account: AccountStore, goProfile: () -> Unit) {
    val running = DownloadManager.tasks.any { it.state == DownloadManager.State.RUNNING }
    val greeting = remember {
        when (java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)) {
            in 5..8 -> "早上好"
            in 9..11 -> "上午好"
            in 12..17 -> "下午好"
            else -> "晚上好"
        }
    }
    Column(Modifier.fillMaxSize()) {
        // Header (same as iOS): avatar + greeting + username, download circle.
        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Image(painterResource(R.drawable.avatar), contentDescription = null,
                modifier = Modifier.size(44.dp).clip(CircleShape).clickable { goProfile() })
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(greeting, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                Text(account.username?.let { "@$it" } ?: if (account.isLoggedIn) "已登录" else "未登录",
                    fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Box {
                Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surface,
                    border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.size(40.dp).clickable { router.push(DownloadsDest) }) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.Default.Download, contentDescription = "下载", modifier = Modifier.size(19.dp))
                    }
                }
                if (running) {
                    Box(Modifier.size(9.dp).clip(CircleShape)
                        .align(Alignment.TopEnd)
                        .background(Pink, CircleShape))
                }
            }
        }
        // Source switch: JM / 紳士 (persisted, mirrors the iOS home tab),
        // stretched across the full width like iOS.
        Surface(shape = RoundedCornerShape(50),
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp)) {
            Row(Modifier.padding(3.dp)) {
                listOf("jm" to "JM", "wnacg" to "紳士").forEach { (value, label) ->
                    val sel = Settings.homeSource == value
                    Surface(shape = RoundedCornerShape(50),
                        color = if (sel) Pink else Color.Transparent,
                        modifier = Modifier.weight(1f).clickable { Settings.updateHomeSource(value) }) {
                        Text(label, fontSize = 13.sp,
                            fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (sel) Color.White
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                            modifier = Modifier.fillMaxWidth().padding(vertical = 7.dp))
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        if (Settings.homeSource != "jm") {
            WnacgHomeScreen(router)
        } else {
            JmHomeContent(router)
        }
    }
}

@Composable
fun JmHomeContent(router: Router) {
    LaunchedEffect(Unit) {
        if (HomeUiState.categories.isEmpty()) {
            try { HomeUiState.categories = JmApi.categories() } catch (e: Exception) {}
        }
    }
    val channels = remember(HomeUiState.categories) {
        listOf(Channel("推荐", null), Channel("最新", "latest"), Channel("随机", "random"), Channel("排行榜", "ranking")) +
            HomeUiState.categories.filter { it.slug.isNotEmpty() }.map { Channel(it.name, it.slug) }
    }
    fun keyOf(ch: Channel) = ch.slug ?: "recommend"
    val selected = channels.indexOfFirst { keyOf(it) == HomeUiState.channelKey }
        .let { if (it >= 0) it else 0 }

    Column(Modifier.fillMaxSize()) {
        ScrollableChannelRow(channels.map { it.name }, selected) {
            HomeUiState.channelKey = keyOf(channels[it])
        }
        val ch = channels[selected]
        when {
            ch.slug == null -> RecommendContent(router)
            ch.slug == "latest" -> PagedGrid(loader = { p -> JmApi.latest(p) }, router = router, key = "latest")
            ch.slug == "random" -> PagedGrid(loader = { p -> if (p == 1) JmApi.randomPool() else emptyList() }, router = router, key = "random")
            ch.slug == "ranking" -> RankingContent(router)
            else -> PagedGrid(loader = { p -> JmApi.categoryFilter(ch.slug, p) }, router = router, key = "cat-${ch.slug}")
        }
    }
}

@Composable
fun ScrollableChannelRow(names: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    LazyRow(contentPadding = PaddingValues(horizontal = 12.dp, vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        items(names.indices.toList()) { i ->
            val sel = i == selected
            Surface(
                shape = RoundedCornerShape(50),
                color = if (sel) Pink else MaterialTheme.colorScheme.surface,
                border = if (sel) null else androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.clickable { onSelect(i) }
            ) {
                Text(names[i], fontSize = 12.sp,
                    color = if (sel) androidx.compose.ui.graphics.Color.White else MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp))
            }
        }
    }
}

@Composable
fun RecommendContent(router: Router) {
    val scope = rememberCoroutineScope()
    val tagRev = BlockTags.revision
    var sections by remember { mutableStateOf(HomeUiState.recommendSections) }
    var randoms by remember { mutableStateOf(HomeUiState.recommendRandoms) }
    var error by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    LaunchedEffect(reload) {
        if (sections != null && reload == 0) return@LaunchedEffect
        try {
            // Gate each section before publishing it (see
            // BlockTags.gatedVisible); the render-time visible() calls
            // below stay as the safety net for gate-timeout stragglers.
            val raw = JmApi.promote().filter { it.first != "連載更新" }
            sections = raw.map { (title, albums) -> title to BlockTags.gatedVisible(albums) }
            randoms = BlockTags.gatedVisible(JmApi.randomPool())
            HomeUiState.recommendSections = sections
            HomeUiState.recommendRandoms = randoms
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = e.message }
    }
    LaunchedEffect(sections, randoms) {
        sections?.forEach { BlockTags.prefetch(scope, it.second) }
        BlockTags.prefetch(scope, randoms)
    }
    when {
        sections == null && error == null -> LoadingBox()
        error != null -> ErrorText(error!!) { error = null; sections = null; reload++ }
        else -> Column(Modifier.fillMaxSize().verticalScroll(HomeUiState.recommendScroll).padding(top = 10.dp, bottom = 20.dp)) {
            sections?.forEach { (title, albums) ->
                val shownAlbums = BlockTags.visible(albums)
                if (shownAlbums.isNotEmpty()) {
                    Text(title, fontSize = 16.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp))
                    LazyRow(contentPadding = PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(shownAlbums, key = { it.id }) { AlbumCard(it, router, Modifier.width(108.dp)) }
                    }
                }
            }
            val shownRandoms = BlockTags.visible(randoms)
            if (shownRandoms.isNotEmpty()) {
                Text("随机推荐", fontSize = 16.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp))
                Column(Modifier.padding(horizontal = 12.dp)) {
                    shownRandoms.chunked(3).forEach { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            row.forEach { AlbumCard(it, router, Modifier.weight(1f)) }
                            repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                        }
                        Spacer(Modifier.height(12.dp))
                    }
                }
            }
        }
    }
}

// ---------------- Search ----------------
private val SEARCH_TYPES = listOf("全部", "作品", "作者", "标签", "登场人物")
private val SEARCH_ORDERS = listOf("最新" to "mr", "最多观看" to "mv", "最多爱心" to "tf", "最多图片" to "mp")

@Composable
fun OptionChipRow(options: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp)) {
        items(options.size) { i ->
            val sel = i == selected
            Surface(
                shape = RoundedCornerShape(50),
                color = if (sel) Pink else MaterialTheme.colorScheme.surface,
                border = if (sel) null else androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.clickable { onSelect(i) }
            ) {
                Text(options[i], fontSize = 13.sp,
                    color = if (sel) Color.White else MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SearchScreen(router: Router, history: HistoryStore) {
    var query by remember { mutableStateOf("") }
    var submitted by remember { mutableStateOf<String?>(null) }
    var queries by remember { mutableStateOf(history.queries()) }
    var orderIdx by remember { mutableIntStateOf(0) }
    var typeIdx by remember { mutableIntStateOf(0) }
    // Bumped on every submit / order / type tap so the result grid is
    // rebuilt and refetched even when the visible key would not change.
    var refreshTick by remember { mutableIntStateOf(0) }
    // Pull-to-refresh on the idle page reshuffles the recommendations
    // (new random page) without touching the search state.
    var recTick by remember { mutableIntStateOf(0) }
    var refreshing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var redirectAlbum by remember { mutableStateOf<JmApi.Album?>(null) }
    val order = SEARCH_ORDERS[orderIdx].second
    val s0 = submitted

    // Pure-numeric queries: the API answers with redirect_aid — jump straight
    // to that album instead of showing an empty result grid.
    LaunchedEffect(s0, order, typeIdx, refreshTick) {
        redirectAlbum = null
        val query2 = s0 ?: return@LaunchedEffect
        if (query2.isEmpty() || !query2.all { it.isDigit() }) return@LaunchedEffect
        try {
            val (_, _, red) = JmApi.search(query2, 1, order, typeIdx)
            if (red != null) {
                val d = JmApi.album(red)
                val authors = (d.optJSONArray("author")?.let { a ->
                    (0 until a.length()).map { a.optString(it) }.filter { x -> x.isNotEmpty() }
                } ?: emptyList())
                val tagList = (d.optJSONArray("tags")?.let { t ->
                    (0 until t.length()).map { t.optString(it) }
                } ?: emptyList())
                redirectAlbum = JmApi.Album(red, d.optString("name"),
                    authors.joinToString(" / "), tagList,
                    d.optString("total_views"), d.optString("likes"))
            }
        } catch (e: Exception) {}
    }

    Column(Modifier.fillMaxSize().padding(top = 10.dp)) {
        OutlinedTextField(
            value = query,
            onValueChange = {
                query = it
                // Clearing the box leaves the search: back to history /
                // recommendations instead of stale results.
                if (it.isBlank()) { submitted = null; redirectAlbum = null }
            },
            placeholder = { Text("搜索标题 / 作者") },
            singleLine = true,
            shape = RoundedCornerShape(50),
            colors = OutlinedTextFieldDefaults.colors(
                unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                focusedContainerColor = MaterialTheme.colorScheme.surface,
                unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
                focusedBorderColor = Pink,
            ),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp),
            trailingIcon = {
                TextButton(onClick = {
                    val q = query.trim()
                    if (q.isNotEmpty()) {
                        submitted = q; refreshTick++
                        history.add(q); queries = history.queries()
                    }
                }) { Text("搜索", color = Pink) }
            }
        )
        OptionChipRow(SEARCH_TYPES, typeIdx) { typeIdx = it; refreshTick++ }
        OptionChipRow(SEARCH_ORDERS.map { it.first }, orderIdx) { orderIdx = it; refreshTick++ }
        val s = submitted
        val red = redirectAlbum
        // Pull down to refetch: search results re-run the current
        // keyword/order/type; the idle page reshuffles recommendations.
        // The indicator is timed out locally — the grid itself shows its
        // own loading state once rebuilt.
        PullToRefreshBox(
            isRefreshing = refreshing,
            onRefresh = {
                if (!refreshing) {
                    refreshing = true
                    if (s == null) recTick++ else refreshTick++
                    scope.launch { delay(700); refreshing = false }
                }
            },
            modifier = Modifier.weight(1f)
        ) {
            Column(Modifier.fillMaxSize()) {
                if (s != null && red != null) {
                    Text("编号直达", fontWeight = FontWeight.Bold, fontSize = 14.sp,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp))
                    LazyVerticalGrid(GridCells.Fixed(3), modifier = Modifier.weight(1f).padding(horizontal = 14.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        item { AlbumCard(red, router) }
                    }
                } else if (s == null) {
                    if (queries.isNotEmpty()) {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("历史", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                            Spacer(Modifier.weight(1f))
                            TextButton(onClick = { history.clear(); queries = emptyList() }) { Text("清空", fontSize = 12.sp) }
                        }
                        LazyRow(contentPadding = PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(queries) { q ->
                                Surface(shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.surface,
                                    border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                    modifier = Modifier.clickable { query = q; submitted = q; refreshTick++ }) {
                                    Text(q, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
                                }
                            }
                        }
                    }
                    Text("同人推荐", fontWeight = FontWeight.Bold, fontSize = 14.sp,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp))
                    // A random page per visit (was pinned to page 1 forever, like iOS);
                    // recTick in the key makes pull-to-refresh draw a new page.
                    key("doujin-rec-$recTick") {
                        PagedGrid(loader = { p -> if (p == 1) JmApi.categoryFilter("doujin", (1..60).random()) else emptyList() }, router = router, key = "doujin-rec-$recTick")
                    }
                } else {
                    // key() forces a full rebuild (state + effects + scroll) on
                    // every submit/order/type change, so the list always refetches.
                    key("search-$s-$order-$typeIdx-$refreshTick") {
                        PagedGrid(loader = { p -> JmApi.search(s, p, order, typeIdx).second },
                            router = router, key = "search-$s-$order-$typeIdx-$refreshTick")
                    }
                }
            }
        }
    }
}

// ---------------- Categories ----------------
@Composable
fun CategoriesScreen(router: Router) {
    var cats by remember { mutableStateOf<List<JmApi.Category>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { try { cats = JmApi.categories() } catch (e: Exception) { error = e.message } }
    when {
        cats == null && error == null -> LoadingBox()
        error != null -> ErrorText(error!!)
        else -> androidx.compose.foundation.lazy.LazyColumn(Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 20.dp)) {
            items(cats!!.filter { it.slug.isNotEmpty() }, key = { it.slug }) { c ->
                Row(Modifier.fillMaxWidth().clickable { router.push(CategoryDest(c.slug, c.name)) }
                    .padding(horizontal = 16.dp, vertical = 15.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(c.name, fontSize = 15.sp)
                    Spacer(Modifier.weight(1f))
                    Text("›", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp), thickness = 0.5.dp)
            }
        }
    }
}

@Composable
fun CategoryPage(dest: CategoryDest, router: Router) {
    Column(Modifier.fillMaxSize()) {
        TopBar(title = dest.name) { router.pop() }
        PagedGrid(loader = { p -> JmApi.categoryFilter(dest.slug, p) }, router = router, key = "catpage-${dest.slug}")
    }
}

@Composable
fun TopBar(title: String, onBack: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = onBack) { Text("‹ 返回", color = Pink, fontSize = 15.sp) }
        Text(title, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = MaterialTheme.colorScheme.onSurface)
    }
}
