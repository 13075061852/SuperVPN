package app.supervpn.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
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
    onNavigate: (ToolDestination) -> Unit,
) {
    val back = { onNavigate(ToolDestination.Menu) }
    BackHandler(enabled = destination != ToolDestination.Menu, onBack = back)
    val menuState = rememberLazyListState()
    AnimatedContent(
        targetState = destination,
        transitionSpec = {
            val direction = if (targetState == ToolDestination.Menu) -1 else 1
            (fadeIn(tween(175)) + slideInHorizontally(tween(220)) { direction * it / 18 })
                .togetherWith(fadeOut(tween(110)))
        },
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

private val themeOptions = listOf("system" to "跟随系统", "dark" to "深色模式", "light" to "浅色模式")

@Composable
private fun ToolsMenuContent(
    menuState: LazyListState,
    onNavigate: (ToolDestination) -> Unit,
) {
    val data = Runtime.data
    val settings = data.settings
    var showThemeDialog by remember { mutableStateOf(false) }
    var showAboutDialog by remember { mutableStateOf(false) }

    val accessLabel = when (settings.perAppMode) {
        "bypass" -> "绕过 ${settings.perAppPackages.size} 个应用"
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
                    DiagnosticTile(AppIcons.Gauge, "网络测速", speedSubtitle, Modifier.weight(1f)) {
                        onNavigate(ToolDestination.SpeedTest)
                    }
                    DiagnosticTile(AppIcons.Terminal, "运行日志", logSubtitle, Modifier.weight(1f)) {
                        onNavigate(ToolDestination.Logs)
                    }
                }
            }
            item {
                ToolGroup("流量分配") {
                    ToolMenuRow(
                        icon = AppIcons.Globe,
                        title = "网站分流",
                        subtitle = "在规则模式下按域名分流",
                        badge = "已启用 ${data.websiteRules.count { it.enabled }}",
                        onClick = { onNavigate(ToolDestination.WebsiteRules) },
                    )
                    ToolMenuRow(
                        icon = AppIcons.Apps,
                        title = "应用分流",
                        subtitle = accessLabel,
                        showDivider = false,
                        onClick = { onNavigate(ToolDestination.AccessControl) },
                    )
                }
            }
            item {
                ToolGroup("偏好设置") {
                    ToolMenuRow(
                        icon = AppIcons.Settings,
                        title = "网络设置",
                        subtitle = "默认$route · IPv6 ${if (settings.ipv6Enabled) "已开启" else "已关闭"}",
                        onClick = { onNavigate(ToolDestination.NetworkSettings) },
                    )
                    ToolMenuRow(
                        icon = AppIcons.Palette,
                        title = "主题外观",
                        subtitle = themeOptions.firstOrNull { it.first == settings.themeMode }?.second ?: "跟随系统",
                        onClick = { showThemeDialog = true },
                    )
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

    if (showThemeDialog) {
        AlertDialog(
            onDismissRequest = { showThemeDialog = false },
            shape = RoundedCornerShape(CardRadius),
            title = { Text("主题外观", style = MaterialTheme.typography.titleLarge) },
            text = {
                Column(Modifier.selectableGroup().verticalScroll(rememberScrollState())) {
                    themeOptions.forEach { (mode, label) ->
                        val selected = settings.themeMode == mode
                        Row(
                            modifier = Modifier.fillMaxWidth()
                                .selectable(selected = selected, role = Role.RadioButton) {
                                    Runtime.setThemeMode(mode)
                                    showThemeDialog = false
                                }
                                .padding(vertical = 14.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = selected, onClick = null)
                            Text(label, fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurface)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showThemeDialog = false }) { Text("关闭") }
            },
        )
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
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    OutlinedCardBox(
        modifier = modifier.fillMaxHeight().clip(RoundedCornerShape(CardRadius))
            .clickable(role = Role.Button, onClick = onClick),
        contentPadding = 12,
    ) {
        Row(
            Modifier.fillMaxWidth().padding(bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Box(
                Modifier.size(34.dp).background(colors.primaryContainer, RoundedCornerShape(CardRadius)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, contentDescription = null, tint = colors.primary, modifier = Modifier.size(20.dp))
            }
            Icon(AppIcons.ChevronRight, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(16.dp))
        }
        Text(title, style = MaterialTheme.typography.titleMedium)
        Text(subtitle, fontSize = 12.sp, lineHeight = 17.sp, color = colors.onSurfaceVariant)
    }
}

@Composable
private fun ToolGroup(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            title, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 2.dp),
        )
        OutlinedCardBox(contentPadding = 0, content = content)
    }
}
