package app.supervpn.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.supervpn.android.BuildConfig
import app.supervpn.android.data.NodePresentation
import app.supervpn.android.data.Runtime

enum class ToolDestination {
    Menu,
    SpeedTest,
    WebsiteRules,
    AccessControl,
    Logs,
    NetworkSettings,
}

@Composable
fun ToolsScreen(
    destination: ToolDestination,
    active: Boolean = true,
    onNavigate: (ToolDestination) -> Unit,
) {
    val back = { onNavigate(ToolDestination.Menu) }
    BackHandler(enabled = active && destination != ToolDestination.Menu, onBack = back)
    val menuState = rememberLazyListState()
    PageTransition(
        targetState = destination,
        forward = { _, to -> to != ToolDestination.Menu },
        label = "工具页切换",
    ) { screen ->
        when (screen) {
            ToolDestination.Menu -> ToolsMenuContent(menuState, onNavigate)
            ToolDestination.SpeedTest -> SpeedTestScreen(back)
            ToolDestination.WebsiteRules -> RoutingScreen("websites", back)
            ToolDestination.AccessControl -> RoutingScreen("apps", back)
            ToolDestination.Logs -> SettingsLogsScreen("logs", back)
            ToolDestination.NetworkSettings -> SettingsLogsScreen("settings", back)
        }
    }
}

private val themeOptions = listOf("system" to "跟随系统", "light" to "浅色模式", "dark" to "深色模式")

@Composable
internal fun websiteRoutingSummary(): String {
    val rules = Runtime.data.websiteRules
    val enabled = remember(rules) { rules.count { it.enabled } }
    return if (Runtime.effectiveMode == "rule") "已启用 $enabled 条规则" else "网站分流仅在规则模式下生效"
}

@Composable
private fun ToolsMenuContent(
    menuState: LazyListState,
    onNavigate: (ToolDestination) -> Unit,
) {
    val data = Runtime.data
    val settings = data.settings
    var showAboutDialog by remember { mutableStateOf(false) }

    val accessLabel = when (settings.perAppMode) {
        "bypass" -> if (settings.perAppPackages.isEmpty()) "接管全部应用" else "绕过 ${settings.perAppPackages.size} 个应用"
        "only" -> if (settings.perAppPackages.isEmpty()) "请先选择应用" else "仅接管 ${settings.perAppPackages.size} 个应用"
        else -> "接管全部应用"
    }
    val speedSubtitle = Runtime.lastSpeedTest?.let {
        if (it.error != null) "上次测速失败" else "上次 ${NodePresentation.formatMbps(it.averageBytesPerSec)}"
    } ?: "延迟与下载速度"
    val errors = Runtime.logs.count { it.level == "error" || it.level == "warn" }
    val logSubtitle = if (errors > 0) "$errors 条警告或错误" else "${Runtime.logs.size} 条记录"
    val route = if (settings.defaultAction == "direct") "直连" else "代理"

    Column(Modifier.fillMaxSize()) {
        Column(Modifier.padding(start = SectionGap, end = SectionGap, top = 6.dp)) {
            PageTopBar(title = "工具")
        }
        ScrollDivider(menuState.canScrollBackward)
        LazyColumn(
            state = menuState,
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(start = SectionGap, end = SectionGap, top = 6.dp, bottom = SectionGap),
            verticalArrangement = Arrangement.spacedBy(SectionGap),
        ) {
            item {
                Row(
                    Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                    horizontalArrangement = Arrangement.spacedBy(SectionGap),
                ) {
                    DiagnosticTile(AppIcons.Gauge, "网络测速", speedSubtitle, Modifier.weight(1f), featured = true) {
                        onNavigate(ToolDestination.SpeedTest)
                    }
                    DiagnosticTile(AppIcons.Terminal, "运行日志", logSubtitle, Modifier.weight(1f), warning = errors > 0) {
                        onNavigate(ToolDestination.Logs)
                    }
                }
            }
            item {
                ToolGroup("分流与网络") {
                    ToolMenuRow(
                        icon = AppIcons.Globe,
                        title = "网站分流",
                        subtitle = websiteRoutingSummary(),
                        onClick = { onNavigate(ToolDestination.WebsiteRules) },
                    )
                    ToolMenuRow(
                        icon = AppIcons.Apps,
                        title = "应用分流",
                        subtitle = accessLabel,
                        onClick = { onNavigate(ToolDestination.AccessControl) },
                    )
                    ToolMenuRow(
                        icon = AppIcons.Settings,
                        title = "网络设置",
                        subtitle = "默认$route · IPv6 ${if (settings.ipv6Enabled) "已开启" else "已关闭"}",
                        showDivider = false,
                        onClick = { onNavigate(ToolDestination.NetworkSettings) },
                    )
                }
            }
            item {
                ToolGroup("偏好设置") {
                    Column(Modifier.padding(SectionGap), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(SectionGap)) {
                            ToolIcon(AppIcons.Palette)
                            Text("主题外观", style = MaterialTheme.typography.titleMedium)
                        }
                        ToolChoices(themeOptions, settings.themeMode) { Runtime.setThemeMode(it) }
                    }
                    HorizontalDivider(Modifier.padding(horizontal = SectionGap), color = LocalSuperVpnColors.current.divider)
                    ToolMenuRow(
                        icon = AppIcons.Info,
                        title = "关于 SuperVPN",
                        subtitle = "Android 版 ${BuildConfig.VERSION_NAME}",
                        showDivider = false,
                        onClick = { showAboutDialog = true },
                    )
                }
            }
        }
    }

    if (showAboutDialog) {
        AlertDialog(
            onDismissRequest = { showAboutDialog = false },
            shape = RoundedCornerShape(CardRadius),
            title = { Text("关于 SuperVPN", style = MaterialTheme.typography.titleLarge) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Android 版 ${BuildConfig.VERSION_NAME}\n框架  Android VpnService (TUN)\n内核  sing-box v1.12.14 (libbox)")
                    Text(
                        "节点和订阅使用 Android Keystore 与 AES-256-GCM 加密保存在本机，与电脑版各自独立。",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = { TextButton(onClick = { showAboutDialog = false }) { Text("确定") } },
        )
    }
}

@Composable
private fun DiagnosticTile(
    icon: ImageVector,
    title: String,
    subtitle: String,
    modifier: Modifier,
    featured: Boolean = false,
    warning: Boolean = false,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(CardRadius)
    val foreground = if (featured) Color.White else colors.onSurface
    val secondary = when {
        featured -> Color(0xFFF0E9FF)
        warning -> LocalSuperVpnColors.current.warning
        else -> colors.onSurfaceVariant
    }
    val background = if (featured) Modifier.connectionBackdrop() else Modifier.background(colors.surface)
    Column(
        modifier.fillMaxHeight().clip(shape).pressClickable(onClick = onClick)
            .clip(shape).then(background).padding(SectionGap),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Box(
                Modifier.size(36.dp).background(
                    if (featured) Color.White.copy(alpha = 0.18f) else colors.primaryContainer, shape,
                ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, null, tint = if (featured) Color.White else colors.primary, modifier = Modifier.size(22.dp))
            }
            Icon(AppIcons.ChevronRight, null, tint = if (featured) Color.White else colors.onSurfaceVariant, modifier = Modifier.size(18.dp))
        }
        Text(title, style = MaterialTheme.typography.titleMedium, color = foreground)
        Text(subtitle, fontSize = 12.sp, lineHeight = 17.sp, color = secondary, modifier = Modifier.padding(top = 3.dp))
    }
}

@Composable
private fun ToolGroup(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            title, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.padding(start = 2.dp),
        )
        OutlinedCardBox(contentPadding = 0, content = content)
    }
}
