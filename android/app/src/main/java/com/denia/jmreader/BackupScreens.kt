package com.denia.jmreader

import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Settings page for the user backup (see UserBackup): export / import
 *  a JSON file, or push / pull the same file on the user's own WebDAV
 *  server. Mirrors the iOS BackupRestoreView. */
@Composable
fun BackupScreen(router: Router, library: LibraryStore, history: HistoryStore) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    remember { WebDav.init(context) }
    var status by remember { mutableStateOf<String?>(null) }
    var statusIsError by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<UserBackup.Parsed?>(null) }
    var davUrl by remember { mutableStateOf(WebDav.baseUrl) }
    var davUser by remember { mutableStateOf(WebDav.username) }
    var davPass by remember { mutableStateOf(WebDav.password) }

    fun setStatus(s: String) { status = s; statusIsError = false }
    fun setError(s: String) { status = s; statusIsError = true }

    @Suppress("DEPRECATION")
    fun appVersion(): String {
        val pi = context.packageManager.getPackageInfo(context.packageName, 0)
        val code = if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong()
        return "${pi.versionName} ($code)"
    }

    fun collectText(): String =
        UserBackup.encode(UserBackup.collect(appVersion(), library, history))

    fun saveDav() {
        WebDav.baseUrl = davUrl
        WebDav.username = davUser
        WebDav.password = davPass
    }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            try {
                val text = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use {
                        String(it.readBytes(), Charsets.UTF_8)
                    } ?: throw UserBackup.BackupException("读取备份文件失败")
                }
                pending = UserBackup.decode(text)
            } catch (e: UserBackup.BackupException) {
                setError(e.message ?: "导入失败")
            } catch (e: Exception) {
                setError("读取备份文件失败：${e.message ?: "未知错误"}")
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        TopBar(title = "备份与恢复") { router.pop() }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
            IosCard(radius = 16.dp, modifier = Modifier.fillMaxWidth()) {
                Column {
                    BackupActionRow("导出备份文件", "生成 JSON 备份，经分享存到其它 App 或文件", busy) {
                        scope.launch {
                            busy = true
                            try {
                                val text = collectText()
                                val file = withContext(Dispatchers.IO) {
                                    File(context.cacheDir, UserBackup.exportFileName()).also {
                                        it.writeText(text, Charsets.UTF_8)
                                    }
                                }
                                val uri = FileProvider.getUriForFile(
                                    context, "${context.packageName}.fileprovider", file)
                                val intent = Intent(Intent.ACTION_SEND).apply {
                                    type = "application/json"
                                    putExtra(Intent.EXTRA_STREAM, uri)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                context.startActivity(Intent.createChooser(intent, "导出备份")
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                setStatus("备份已生成，选择要保存到的位置")
                            } catch (e: Exception) {
                                setError("导出失败：${e.message ?: "未知错误"}")
                            }
                            busy = false
                        }
                    }
                    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp), thickness = 0.5.dp)
                    BackupActionRow("导入备份文件", "选择之前导出的备份文件并恢复", busy) {
                        importLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            IosCard(radius = 16.dp, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Text("WebDAV", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(davUrl, { davUrl = it }, singleLine = true,
                        placeholder = { Text("服务器地址，如 https://dav.example.com/jm") },
                        modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(davUser, { davUser = it }, singleLine = true,
                        placeholder = { Text("账号") }, modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(davPass, { davPass = it }, singleLine = true,
                        placeholder = { Text("密码（加密后只存本机）") },
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(10.dp))
                    OutlinedButton(onClick = { saveDav(); setStatus("WebDAV 设置已保存") },
                        shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
                        Text("保存 WebDAV 设置", color = Pink)
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            IosCard(radius = 16.dp, modifier = Modifier.fillMaxWidth()) {
                Column {
                    BackupActionRow("备份到 WebDAV", "上传为 ${UserBackup.FILE_NAME}", busy) {
                        saveDav()
                        scope.launch {
                            busy = true
                            try {
                                WebDav.upload(collectText().toByteArray(Charsets.UTF_8))
                                setStatus("已备份到 WebDAV")
                            } catch (e: Exception) {
                                setError(e.message ?: "备份失败")
                            }
                            busy = false
                        }
                    }
                    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp), thickness = 0.5.dp)
                    BackupActionRow("从 WebDAV 恢复", "下载 ${UserBackup.FILE_NAME} 并恢复", busy) {
                        saveDav()
                        scope.launch {
                            busy = true
                            try {
                                val data = WebDav.download()
                                pending = UserBackup.decode(String(data, Charsets.UTF_8))
                            } catch (e: Exception) {
                                setError(e.message ?: "恢复失败")
                            }
                            busy = false
                        }
                    }
                }
            }
            status?.let {
                Spacer(Modifier.height(12.dp))
                Text(it, fontSize = 13.sp,
                    color = if (statusIsError) MaterialTheme.colorScheme.error else Pink)
            }
            Spacer(Modifier.height(12.dp))
            Text("备份包含本地收藏、阅读进度、观看历史、搜索历史、屏蔽名单、阅读统计、设置与线路、本地书籍的阅读位置。不包含账号登录信息、书籍文件和已下载的图片。",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }

    pending?.let { p ->
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text("恢复这份备份？") },
            text = { Text(restoreSummary(p)) },
            confirmButton = {
                TextButton(onClick = {
                    UserBackup.apply(p, library, history)
                    pending = null
                    setStatus("已恢复备份，收藏、进度与设置已更新")
                }) { Text("恢复", color = Pink) }
            },
            dismissButton = {
                TextButton(onClick = { pending = null }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun BackupActionRow(title: String, subtitle: String, busy: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(enabled = !busy) { onClick() }
        .padding(horizontal = 16.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp)
            Text(subtitle, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (busy) CircularProgressIndicator(color = Pink, modifier = Modifier.size(18.dp))
        else Text("›", fontSize = 18.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun restoreSummary(p: UserBackup.Parsed): String {
    val whenText = if (p.createdAtSec > 0) {
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(Date((p.createdAtSec * 1000).toLong()))
    } else "未知时间"
    return "备份时间：$whenText\n收藏 ${p.favCount} 本 · 阅读进度 ${p.progressCount} 条\n收藏取并集、进度取较新的一份，其余数据按备份覆盖。"
}
