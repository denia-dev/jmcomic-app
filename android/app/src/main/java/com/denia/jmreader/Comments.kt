package com.denia.jmreader

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/** The user's own posted comments, kept locally per album. JM accepts a
 *  comment (the official app shows it right away) but the mobile `forum`
 *  list does not pick new comments up promptly (~30 min in live tests), so
 *  a successful post is echoed locally and merged into the list until the
 *  server list catches up. Mirrors the iOS OwnCommentStore. */
object OwnCommentStore {
    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences("jm.owncomments", Context.MODE_PRIVATE)

    private fun key(albumId: String) = "ownComments.v1.$albumId"

    fun load(ctx: Context, albumId: String): List<JmApi.Comment> {
        val raw = prefs(ctx).getString(key(albumId), null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val out = mutableListOf<JmApi.Comment>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                out.add(
                    JmApi.Comment(
                        cid = o.optString("cid"), name = o.optString("name"),
                        contentHtml = o.optString("content"), addtime = o.optString("addtime"),
                        photo = "", parentId = "",
                    )
                )
            }
            out
        } catch (e: Exception) { emptyList() }
    }

    fun add(ctx: Context, albumId: String, comment: JmApi.Comment) {
        val rows = JSONArray()
        fun put(c: JmApi.Comment) {
            rows.put(JSONObject().apply {
                put("cid", c.cid); put("name", c.name)
                put("content", c.contentHtml); put("addtime", c.addtime)
            })
        }
        put(comment)
        for (c in load(ctx, albumId)) {
            if (rows.length() >= 20) break
            put(c)
        }
        prefs(ctx).edit().putString(key(albumId), rows.toString()).apply()
    }
}

// ---------------- Comments ----------------
@Composable
fun CommentsScreen(dest: CommentsDest, router: Router, account: AccountStore) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var comments by remember { mutableStateOf<List<JmApi.Comment>>(emptyList()) }
    var total by remember { mutableStateOf<Int?>(null) }
    var page by remember { mutableStateOf(0) }
    var pageSize by remember { mutableStateOf(10) }
    var hasMore by remember { mutableStateOf(true) }
    var loading by remember { mutableStateOf(false) }
    var loadedOnce by remember { mutableStateOf(false) }
    var firstFailed by remember { mutableStateOf(false) }
    var moreFailed by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var noticeIsError by remember { mutableStateOf(false) }
    var echoes by remember { mutableStateOf<List<JmApi.Comment>>(emptyList()) }

    val pendingEchoes = echoes.filter { e -> comments.none { it.name == e.name && it.text == e.text } }
    val visible = pendingEchoes + comments
    val displayTotal = total?.plus(pendingEchoes.size)

    suspend fun loadFirst() {
        loading = true; firstFailed = false; moreFailed = false
        try {
            val p = JmApi.commentsPage(dest.id, 1)
            comments = p.comments; pageSize = p.pageSize
            total = p.total; hasMore = p.hasMore; page = 1; loadedOnce = true
        } catch (e: Exception) {
            firstFailed = true; loadedOnce = true
        } finally { loading = false }
    }

    suspend fun loadMore() {
        if (!loadedOnce || !hasMore || loading || firstFailed) return
        loading = true; moreFailed = false
        try {
            val p = JmApi.commentsPage(dest.id, page + 1, pageSize)
            val known = comments.map { it.stableKey }.toHashSet()
            comments = comments + p.comments.filter { it.stableKey !in known }
            pageSize = p.pageSize
            if (p.total != null) total = p.total
            hasMore = p.hasMore; page += 1
        } catch (e: Exception) {
            moreFailed = true
        } finally { loading = false }
    }

    fun send() {
        val text = draft.trim()
        if (text.isEmpty() || sending) return
        sending = true; notice = null
        scope.launch {
            try {
                val msg = JmApi.sendComment(dest.id, text)
                val now = System.currentTimeMillis() / 1000
                val echo = JmApi.Comment(
                    cid = "local-$now", name = account.username ?: "我",
                    contentHtml = text, addtime = now.toString(), photo = "", parentId = "",
                )
                OwnCommentStore.add(context, dest.id, echo)
                echoes = listOf(echo) + echoes
                draft = ""
                notice = msg; noticeIsError = false
                loadFirst()
            } catch (e: JmApi.ApiException) {
                notice = e.message ?: "发送失败，请稍后重试（草稿已保留）"; noticeIsError = true
            } catch (e: Exception) {
                notice = "发送失败，请稍后重试（草稿已保留）"; noticeIsError = true
            } finally { sending = false }
        }
    }

    LaunchedEffect(dest.id) {
        echoes = OwnCommentStore.load(context, dest.id)
        loadFirst()
    }

    Column(Modifier.fillMaxSize()) {
        TopBar(title = displayTotal?.let { "评论（$it）" } ?: "评论") { router.pop() }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                !loadedOnce && loading -> LoadingBox()
                firstFailed && visible.isEmpty() -> Column(
                    Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text("评论加载失败", fontSize = 16.sp, fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface)
                    Spacer(Modifier.height(12.dp))
                    Button(onClick = { scope.launch { loadFirst() } },
                        colors = ButtonDefaults.buttonColors(containerColor = Pink)) {
                        Text("重试", color = Color.White)
                    }
                }
                loadedOnce && visible.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("暂无评论", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                else -> LazyColumn(Modifier.fillMaxSize()) {
                    itemsIndexed(visible, key = { _, c -> c.stableKey }) { idx, c ->
                        CommentRow(c)
                        if (c.stableKey == comments.lastOrNull()?.stableKey) {
                            LaunchedEffect(c.stableKey, comments.size) { loadMore() }
                        }
                        if (idx < visible.lastIndex) {
                            HorizontalDivider(modifier = Modifier.padding(start = 64.dp),
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                        }
                    }
                    item {
                        when {
                            loading && loadedOnce -> Box(
                                Modifier.fillMaxWidth().padding(14.dp), contentAlignment = Alignment.Center,
                            ) { CircularProgressIndicator(Modifier.size(22.dp), color = Pink) }
                            moreFailed -> TextButton(
                                onClick = { scope.launch { loadMore() } },
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text("加载失败，点此重试", color = Pink, fontSize = 13.sp) }
                            !hasMore && comments.size > pageSize -> Text(
                                "— 没有更多了 —", fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.fillMaxWidth().padding(14.dp),
                            )
                        }
                    }
                }
            }
        }
        notice?.let {
            Text(
                it, fontSize = 12.sp,
                color = if (noticeIsError) Color.Red else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
            )
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        if (account.isLoggedIn) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                OutlinedTextField(
                    value = draft, onValueChange = { draft = it },
                    placeholder = { Text("写下你的评论…") },
                    minLines = 1, maxLines = 4,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                if (sending) {
                    CircularProgressIndicator(Modifier.size(24.dp).padding(bottom = 8.dp), color = Pink)
                } else {
                    TextButton(
                        onClick = { send() },
                        enabled = draft.trim().isNotEmpty(),
                    ) { Text("发送", color = Pink, fontWeight = FontWeight.SemiBold, fontSize = 15.sp) }
                }
            }
        } else {
            Text(
                "登录后可发表评论", fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
            )
        }
    }
}

@Composable
private fun CommentRow(c: JmApi.Comment) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            Modifier.size(38.dp).clip(CircleShape)
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            val url = JmApi.avatarUrl(c.photo)
            if (url != null) {
                AsyncImage(
                    model = url, contentDescription = null,
                    contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize(),
                )
            } else {
                Icon(Icons.Filled.Person, contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
            }
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(c.name, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f, fill = false))
                Spacer(Modifier.weight(1f))
                Text(c.dateText, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.height(3.dp))
            Text(if (c.text.isEmpty()) "[图片]" else c.text, fontSize = 15.sp,
                color = MaterialTheme.colorScheme.onSurface)
        }
    }
}
