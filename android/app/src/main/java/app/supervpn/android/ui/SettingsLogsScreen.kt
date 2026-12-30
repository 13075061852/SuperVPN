package app.supervpn.android.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.graphics.vector.ImageVector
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
    val settingsList = rememberLazyListState()
    PageTransition(
        targetState = tab,
        forward = { _, to -> to == "logs" },
        label = "设置与日志",
    ) { current ->
        if (current == "settings") SettingsTab(settingsList, onBack) { tab = "logs" }
        else LogsTab(onBack) { tab = "settings" }
    }
}

@Composable
private fun SettingsHeading(icon: ImageVector, title: String) {
    val colors = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(
            Modifier.size(28.dp).background(colors.primaryContainer, RoundedCornerShape(CardRadius)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, Modifier.size(18.dp), tint = colors.primary)
        }
        Text(title, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun SettingsTab(listState: LazyListState, onBack: (() -> Unit)?, openLogs: () -> Unit) {
    val settings = Runtime.data.settings
    val colors = MaterialTheme.colorScheme
    var confirmInsecure by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        Column(Modifier.padding(start = SectionGap, end = SectionGap, top = 6.dp)) {
            PageTopBar(title = "网络设置", onBack = onBack, actions = {
                IconButton(onClick = openLogs) { Icon(AppIcons.Terminal, "运行日志") }
            })
        }
        ScrollDivider(listState.canScrollBackward)
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = SectionGap, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(SectionGap),
        ) {
            item {
                OutlinedCardBox {
                    SettingsHeading(AppIcons.Routing, "默认路由")
                    Spacer(Modifier.height(8.dp))
                    Text("规则模式未匹配到网站时采用的出站方式", fontSize = 13.sp, color = colors.onSurfaceVariant)
                    Spacer(Modifier.height(10.dp))
                    ToolChoices(listOf("proxy" to "走代理", "direct" to "直连"), settings.defaultAction) {
                        Runtime.setDefaultAction(it)
                    }
                }
            }
            item {
                OutlinedCardBox {
                    SettingsHeading(AppIcons.Tools, "连接选项")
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
                    SettingsHeading(AppIcons.Shield, "证书与存储")
                    Spacer(Modifier.height(6.dp))
                    SettingToggleRow(
                        title = "允许节点跳过证书验证",
                        subtitle = "仅影响明确要求跳过验证的节点。关闭后所有节点都将验证证书。",
                        checked = settings.allowInsecureNodes,
                        onCheckedChange = { if (it) confirmInsecure = true else Runtime.setAllowInsecureNodes(false) },
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
                            .background(colors.surfaceVariant, RoundedCornerShape(CardRadius))
                            .padding(10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(AppIcons.Info, null, tint = colors.primary, modifier = Modifier.size(16.dp))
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

@OptIn(ExperimentalLayoutApi::class)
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
            val paused = frozen != null
            val statusTint by animateColorAsState(
                if (paused) LocalSuperVpnColors.current.warning else MaterialTheme.colorScheme.primary,
                tween(160), label = "日志刷新状态",
            )
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    Modifier.align(Alignment.CenterVertically),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(Modifier.size(7.dp).background(statusTint, CircleShape))
                    Text(
                        if (paused) "已暂停 · ${entries.size} 条" else "显示 ${entries.size} / ${logs.size}",
                        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Row(Modifier.align(Alignment.CenterVertically)) {
                    TextButton(
                        onClick = { frozen = if (frozen == null) logs else null },
                        contentPadding = PaddingValues(horizontal = 6.dp),
                    ) {
                        Crossfade(paused, animationSpec = tween(140), label = "切换日志刷新") {
                            Text(if (it) "继续刷新" else "暂停刷新", fontSize = 13.sp)
                        }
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
                        Crossfade(copied, animationSpec = tween(150), label = "复制日志反馈") {
                            Icon(if (it) AppIcons.Check else AppIcons.Copy, null, Modifier.size(16.dp))
                        }
                        Text(if (copied) "已复制" else "复制所示", Modifier.padding(start = 4.dp), fontSize = 13.sp)
                    }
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
    OutlinedCardBox(contentPadding = 0) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = SectionGap, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BadgePill(label, background = bg, contentColor = fg)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    entry.message, fontSize = 13.sp, lineHeight = 19.sp,
                    color = if (entry.level == "error") ext.danger else colors.onSurface,
                )
                Text(
                    entry.formattedTime(), fontSize = 12.sp, fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Medium, color = colors.onSurfaceVariant,
                )
            }
        }
    }
}
