package app.supervpn.android.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.supervpn.android.data.MAX_IMPORT_BYTES
import app.supervpn.android.data.SubscriptionException
import app.supervpn.android.data.findSubscription
import app.supervpn.android.data.planImport
import app.supervpn.android.data.readImportFile
import app.supervpn.android.data.Runtime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class ImportAction { Edit, Paste, File }

@Composable
fun ImportSourceDialog(initialAction: ImportAction, onDismiss: () -> Unit, onImported: (String, String) -> Unit) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    // Deliberately keep credentials out of saved instance state.
    var content by remember { mutableStateOf("") }
    var fromFile by remember { mutableStateOf(false) }
    var reveal by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val summarized = fromFile || content.length > 8192
    val existing = remember(content, fromFile, Runtime.data.subscriptions) {
        !fromFile && Runtime.data.findSubscription(content.trim()) != null
    }

    fun replace(text: String, file: Boolean = false) {
        if (text.length > MAX_IMPORT_BYTES) {
            error = "内容不能超过 2 MB"
            return
        }
        fromFile = file
        content = text
        reveal = false
        error = null
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            busy = true
            scope.launch {
                try {
                    val text = withContext(Dispatchers.IO) {
                        context.contentResolver.openInputStream(uri)?.use(::readImportFile)
                    }
                    if (text == null) error = "无法读取文件" else replace(text, true)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    error = "请选择 2 MB 以内的非空 UTF-8 文本文件"
                } finally {
                    busy = false
                }
            }
        }
    }

    fun paste() {
        val text = runCatching { clipboard.getText()?.text?.trim() }.getOrNull()
        if (text.isNullOrBlank()) error = "剪贴板中没有文本" else replace(text)
    }

    fun pickFile() {
        runCatching { filePicker.launch(arrayOf("*/*")) }.onFailure { error = "无法打开系统文件选择器" }
    }

    LaunchedEffect(initialAction) {
        when (initialAction) {
            ImportAction.Paste -> paste()
            ImportAction.File -> pickFile()
            ImportAction.Edit -> Unit
        }
    }

    fun submit() {
        if (busy || content.isBlank()) return
        busy = true
        error = null
        val input = content
        val title = name.trim()
        val local = fromFile
        scope.launch {
            try {
                val before = Runtime.data
                val plan = withContext(Dispatchers.IO) { before.planImport(input, title, local) }
                val source = plan.subscription
                if (before !== Runtime.data || !Runtime.saveImport(plan)) {
                    error = Runtime.saveError ?: "未能保存节点，请重试"
                    return@launch
                }
                val summary = buildString {
                    append(when {
                        source == null -> "已导入 ${plan.nodes.size} 个节点"
                        existing -> "订阅已更新"
                        else -> "订阅已导入"
                    })
                    if (plan.skipped > 0) append("，跳过 ${plan.skipped} 条重复或无效记录")
                }
                Runtime.appendLog(summary)
                onImported(source?.id ?: MANUAL_NODES, summary)
            } catch (e: CancellationException) {
                throw e
            } catch (e: SubscriptionException) {
                // Parser errors may include the original input. Only show known, safe diagnostics.
                error = when {
                    e.message?.startsWith("订阅服务器返回 HTTP ") == true -> e.message
                    e.message?.startsWith("订阅服务器证书验证失败") == true -> e.message
                    e.message?.startsWith("订阅下载失败") == true -> "订阅下载失败，请检查地址和网络"
                    else -> "没有可用节点，请检查链接、Base64 或 Clash YAML 格式"
                }
            } catch (_: IllegalArgumentException) {
                error = "没有新增节点，请检查输入是否重复或格式有误"
            } catch (_: Exception) {
                error = "导入失败，请检查内容后重试"
            } finally {
                busy = false
            }
        }
    }

    val shape = RoundedCornerShape(CardRadius)
    FormDialog(
        title = "导入节点或订阅",
        onDismiss = onDismiss,
        error = error,
        actions = {
            TextButton(onClick = onDismiss) { Text("取消") }
            Button(onClick = { submit() }, shape = shape, enabled = !busy && content.isNotBlank()) {
                Text(if (busy) "处理中…" else if (existing) "更新" else "导入")
            }
        },
    ) {
        Text(
            "支持 HTTPS 订阅、单条或多行节点链接、Base64 和 Clash YAML 文件。",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = ::paste,
                modifier = Modifier.weight(1f), enabled = !busy, shape = shape, contentPadding = PaddingValues(6.dp),
            ) {
                Icon(AppIcons.Copy, null, Modifier.size(17.dp))
                Spacer(Modifier.width(5.dp))
                Text("粘贴")
            }
            OutlinedButton(
                onClick = ::pickFile,
                modifier = Modifier.weight(1f), enabled = !busy, shape = shape, contentPadding = PaddingValues(6.dp),
            ) {
                Icon(AppIcons.Subscriptions, null, Modifier.size(17.dp))
                Spacer(Modifier.width(5.dp))
                Text("选文件")
            }
        }
        if (summarized) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (fromFile) "已读取文件，将按本地节点导入" else "已粘贴 ${content.length} 个字符",
                    Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                )
                TextButton(onClick = { replace("") }, enabled = !busy) { Text("清除") }
            }
        } else {
            OutlinedTextField(
                value = content, onValueChange = { if (it.length > MAX_IMPORT_BYTES) error = "内容不能超过 2 MB" else { content = it; error = null } },
                label = { Text("订阅地址或节点链接") },
                minLines = 2, maxLines = 4, enabled = !busy, shape = shape, modifier = Modifier.fillMaxWidth(),
                visualTransformation = if (reveal) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                trailingIcon = {
                    if (content.isNotEmpty()) {
                        TextButton(enabled = !busy, onClick = { reveal = !reveal }) { Text(if (reveal) "隐藏" else "显示", fontSize = 13.sp) }
                    }
                },
            )
        }
        OutlinedTextField(
            value = name, onValueChange = { name = it.take(80) },
            label = { Text("名称（可选）") }, singleLine = true,
            enabled = !busy, shape = shape, modifier = Modifier.fillMaxWidth(),
        )
        if (existing) Text("已有相同订阅，将刷新原订阅。", color = MaterialTheme.colorScheme.primary, fontSize = 13.sp)
    }
}
