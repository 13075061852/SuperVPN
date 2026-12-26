package app.supervpn.android.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.supervpn.android.BuildConfig
import app.supervpn.android.data.LogEntry
import app.supervpn.android.data.Runtime
import kotlinx.coroutines.delay

@Composable
fun SettingsLogsScreen(
    initialTab: String = "settings",
    onBack: (() -> Unit)? = null,
) {
    var tab by rememberSaveable(initialTab) { mutableStateOf(initialTab) }
    AnimatedContent(
        targetState = tab,
        transitionSpec = { fadeIn(tween(175)).togetherWith(fadeOut(tween(100))) },
        label = "设置与日志",
    ) { current ->
        if (current == "settings") SettingsTab(onBack) { tab = "logs" }
        else LogsTab(onBack) { tab = "settings" }
    }
}

@Composable
private fun SettingsTab(onBack: (() -> Unit)?, openLogs: () -> Unit) {
    val settings = Runtime.data.settings
    val colors = MaterialTheme.colorScheme
    var confirmInsecure by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        Column(Modifier.padding(start = SectionGap, end = SectionGap, top = 6.dp)) {
            PageTopBar(title = "网络设置", onBack = onBack, actions = {
                IconButton(onClick = openLogs) { Icon(AppIcons.Terminal, "运行日志") }
            })
        }
        val listState = rememberLazyListState()
        ScrollDivider(listState.canScrollBackward)
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = SectionGap, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(SectionGap),
        ) {
            item {
                OutlinedCardBox {
                    Text("默认路由", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(4.dp))
                    Text("规则模式未匹配到网站时采用的出站方式", fontSize = 13.sp, color = colors.onSurfaceVariant)
                    Spacer(Modifier.height(10.dp))
                    ToolChoices(listOf("proxy" to "走代理", "direct" to "直连"), settings.defaultAction) {
                        Runtime.setDefaultAction(it)
                    }
                }
            }
            item {
                OutlinedCardBox {
                    Text("连接选项", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(6.dp))
                    SettingToggleRow(
                        title = "局域网直连",
                        subtitle = "访问路由器、打印机等私网设备时绕过代理",
                        checked = settings.bypassLan,
                        onCheckedChange = { Runtime.setBypassLan(it) },
                    )
                    HorizontalDivider(color = LocalSuperVpnColors.current.divider)
                    SettingToggleRow(
                        title = "IPv6 隧道",
                        subtitle = "连接时检查当前网络，缺少可用的 IPv6 路由时自动使用 IPv4",
                        checked = settings.ipv6Enabled,
                        onCheckedChange = { Runtime.setIpv6Enabled(it) },
                    )
                    HorizontalDivider(color = LocalSuperVpnColors.current.divider)
                    SettingToggleRow(
                        title = "由节点解析代理域名",
                        subtitle = "若应用不兼容虚拟地址，可关闭此项，改用加密 DNS。",
                        checked = settings.nodeDns,
                        onCheckedChange = { Runtime.setNodeDns(it) },
                    )
                }
            }
            item {
                OutlinedCardBox {
                    Text("证书与存储", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(6.dp))
                    SettingToggleRow(
                        title = "允许节点跳过证书验证",
                        subtitle = "仅影响明确要求跳过验证的节点。关闭后所有节点都将验证证书。",
                        checked = settings.allowInsecureNodes,
                        onCheckedChange = { if (it) confirmInsecure = true else Runtime.setAllowInsecureNodes(false) },
                    )
                    Spacer(Modifier.height(10.dp))
                    HorizontalDivider(color = LocalSuperVpnColors.current.divider)
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(AppIcons.Shield, null, tint = colors.primary, modifier = Modifier.size(16.dp))
                        Text(
                            "节点和订阅使用 Android Keystore 加密保存。与电脑端独立存储。",
                            fontSize = 12.sp, color = colors.onSurfaceVariant, lineHeight = 18.sp,
                        )
                    }
                }
            }
            item {
                Text(
                    "SuperVPN ${BuildConfig.VERSION_NAME} · sing-box v1.12.14",
                    fontSize = 12.sp, color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 12.dp),
                )
            }
        }
    }

    if (confirmInsecure) {
        ToolConfirmation(
            "允许跳过证书验证？",
            "标记为 insecure 的节点将不再验证服务端证书。请仅在确认风险后开启。",
            "允许", destructive = true, onDismiss = { confirmInsecure = false },
        ) {
            Runtime.setAllowInsecureNodes(true)
            confirmInsecure = false
        }
    }
}

private val logFilters = listOf(
    "all" to "全部", "issues" to "异常", "warn" to "警告", "error" to "错误", "info" to "信息",
)

@Composable
private fun LogsTab(onBack: (() -> Unit)?, openSettings: () -> Unit) {
    val clipboard = LocalClipboardManager.current
    var query by remember { mutableStateOf("") }
    var level by remember { mutableStateOf("all") }
    var frozen by remember { mutableStateOf<List<LogEntry>?>(null) }
    var clearing by remember { mutableStateOf(false) }
    var copied by remember(query, level, frozen) { mutableStateOf(false) }
    val logs = frozen ?: Runtime.logs.toList()
    val entries = remember(logs, level, query) { filterLogs(logs, query, level) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1800L)
            copied = false
        }
    }
    val listState = rememberLazyListState()
    PinnedToolList(
        state = listState,
        title = {
            PageTopBar(title = "运行日志", onBack = onBack, actions = {
                IconButton(onClick = openSettings) { Icon(AppIcons.Settings, "网络设置") }
                IconButton(
                    onClick = { clearing = true },
                    enabled = Runtime.logs.isNotEmpty(),
                ) { Icon(AppIcons.Trash, "清空全部日志", modifier = Modifier.size(20.dp)) }
            })
        },
        controls = {
            ToolSearch(query, "搜索日志内容") {
                query = it
                listState.requestScrollToItem(0)
            }
        },
        filters = {
            ToolChoices(logFilters, level) {
                level = it
                listState.requestScrollToItem(0)
            }
        },
        status = {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (frozen == null) "显示 ${entries.size} / ${logs.size}" else "已暂停 · ${entries.size} 条",
                    modifier = Modifier.weight(1f),
                    fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(
                    onClick = { frozen = if (frozen == null) logs else null },
                    contentPadding = PaddingValues(horizontal = 6.dp),
                ) {
                    Text(if (frozen == null) "暂停刷新" else "继续刷新", fontSize = 13.sp)
                }
                TextButton(
                    onClick = {
                        val text = entries.asReversed().joinToString("\n") {
                            "[${it.formattedTime()}] [${it.level.uppercase()}] ${it.message}"
                        }
                        clipboard.setText(AnnotatedString(text))
                        copied = true
                    },
                    enabled = entries.isNotEmpty(),
                    contentPadding = PaddingValues(horizontal = 6.dp),
                ) {
                    Text(if (copied) "已复制" else "复制所示", fontSize = 13.sp)
                }
            }
        },
    ) {
        if (entries.isEmpty()) {
            item {
                EmptyStateCard(
                    AppIcons.Terminal,
                    if (logs.isEmpty()) "暂无运行日志" else "没有匹配的日志",
                    when {
                        frozen != null -> "列表已暂停刷新，可继续刷新或调整筛选条件。"
                        logs.isEmpty() -> "连接或更新订阅后可在这里查看运行记录。"
                        else -> "试试其他关键词，或切换日志级别。"
                    },
                )
            }
        } else {
            items(entries) { LogRow(it) }
        }
    }

    if (clearing) {
        ToolConfirmation(
            "清空全部日志？", "将同时删除未显示的运行日志，操作无法撤销。",
            "清空", destructive = true, onDismiss = { clearing = false },
        ) {
            Runtime.clearLogs()
            frozen = null
            copied = false
            clearing = false
        }
    }
}

@Composable
private fun LogRow(entry: LogEntry) {
    val ext = LocalSuperVpnColors.current
    val colors = MaterialTheme.colorScheme
    val (label, bg, fg) = when (entry.level) {
        "error" -> Triple("错误", ext.dangerContainer, ext.danger)
        "warn" -> Triple("警告", ext.warningContainer, ext.warning)
        else -> Triple("信息", colors.surfaceVariant, colors.onSurfaceVariant)
    }
    OutlinedCardBox(contentPadding = 10) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BadgePill(label, background = bg, contentColor = fg)
            Text(
                entry.formattedTime(), fontSize = 12.sp, fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Medium, color = colors.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(
            entry.message, fontSize = 13.sp, fontFamily = FontFamily.Monospace, lineHeight = 19.sp,
            color = if (entry.level == "error") ext.danger else colors.onSurface,
        )
    }
}
