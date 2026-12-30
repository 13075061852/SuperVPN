package app.supervpn.android.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.supervpn.android.data.NodePresentation
import app.supervpn.android.data.Runtime
import app.supervpn.android.data.TrafficSample
import app.supervpn.android.data.appScope
import kotlinx.coroutines.delay

@Composable
fun DashboardScreen(
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onOpenNodes: () -> Unit,
    onOpenImport: () -> Unit,
    onOpenTool: (ToolDestination) -> Unit = {},
    onQuickImport: (ImportAction) -> Unit = { onOpenImport() },
) {
    val data = Runtime.data
    val connected = Runtime.connected
    val needsImport = !connected && data.nodes.isEmpty()
    val enabledRules = remember(data.websiteRules) { data.websiteRules.count { it.enabled } }
    val list = rememberLazyListState()
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(start = SectionGap + 2.dp, end = SectionGap, top = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.size(32.dp).background(MaterialTheme.colorScheme.primary, RoundedCornerShape(CardRadius)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(AppIcons.Brand, null, Modifier.size(23.dp), tint = MaterialTheme.colorScheme.onPrimary)
            }
            Spacer(Modifier.width(9.dp))
            Text(
                "SuperVPN", modifier = Modifier.weight(1f), fontWeight = FontWeight.Bold,
                letterSpacing = (-0.65).sp, fontSize = 21.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            IconButton(onClick = { onOpenTool(ToolDestination.Logs) }) {
                Icon(AppIcons.Terminal, "运行日志", Modifier.size(22.dp))
            }
            IconButton(onClick = { onOpenTool(ToolDestination.NetworkSettings) }) {
                Icon(AppIcons.Tools, "网络设置", Modifier.size(22.dp))
            }
        }
        ScrollDivider(list.canScrollBackward)
        LazyColumn(
            state = list,
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(start = SectionGap, end = SectionGap, top = 4.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(SectionGap),
        ) {
            item {
                ConnectionPanel(
                    needsImport = needsImport,
                    onAction = when {
                        connected -> onDisconnect
                        needsImport -> onOpenImport
                        else -> onConnect
                    },
                    onOpenNodes = onOpenNodes,
                    onQuickImport = onQuickImport,
                )
            }

            Runtime.lastError?.let { error ->
                item {
                    val ext = LocalSuperVpnColors.current
                    OutlinedCardBox(containerColor = ext.dangerContainer, borderColor = Color.Transparent) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(AppIcons.Info, null, Modifier.size(18.dp), tint = ext.danger)
                            Spacer(Modifier.width(8.dp))
                            Text(error, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = ext.danger)
                            TextButton(onClick = { Runtime.lastError = null }) { Text("关闭", color = ext.danger) }
                        }
                    }
                }
            }
            item { ModePanel(onOpenTool) }
            item { RoutingShortcuts(enabledRules, onOpenTool) }
            if (connected) item { TrafficPanel() }
        }
    }
}

@Composable
private fun ConnectionPanel(
    needsImport: Boolean,
    onAction: () -> Unit,
    onOpenNodes: () -> Unit,
    onQuickImport: (ImportAction) -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val connected = Runtime.connected
    val busy = Runtime.busy
    val enlarged = LocalDensity.current.fontScale > 1.2f
    val shortScreen = LocalConfiguration.current.screenHeightDp < 480
    val label = when {
        busy -> Runtime.status
        connected -> "断开连接"
        needsImport -> "导入节点或订阅"
        else -> "点击连接"
    }
    val endColor by animateColorAsState(
        if (connected) Color(0xFF245F86) else Color(0xFF8C4CEE), tween(320), label = "连接底色",
    )
    Surface(
        shape = RoundedCornerShape(CardRadius), color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column {
            Row(
                Modifier.fillMaxWidth()
                    .connectionBackdrop(endColor)
                    .clickable(
                        interactionSource = interaction, indication = null,
                        enabled = !busy && (connected || !Runtime.modeBusy),
                        role = Role.Button, onClickLabel = label, onClick = onAction,
                    )
                    .padding(horizontal = if (enlarged) 14.dp else 18.dp, vertical = if (shortScreen) 9.dp else 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(if (shortScreen) 2.dp else 6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        val dot by animateColorAsState(
                            when {
                                busy -> Color(0xFFFFD693)
                                connected -> Color(0xFF74FAD2)
                                else -> Color(0xFFDBCDFF)
                            }, tween(240), label = "状态指示",
                        )
                        Box(Modifier.size(8.dp).background(dot, CircleShape))
                        Text(Runtime.status, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                    }
                    if (connected) {
                        ConnectionTimer()
                    } else {
                        Text(
                            when {
                                busy -> "请稍候"
                                needsImport -> "添加线路"
                                else -> "点击连接"
                            }, color = Color.White, fontWeight = FontWeight.Bold, fontSize = if (enlarged) 21.sp else 25.sp,
                        )
                    }
                    Text(
                        when {
                            busy -> if (enlarged) "正在更新服务" else "正在更新 VPN 服务"
                            connected -> label
                            needsImport -> if (enlarged) "导入订阅或节点" else "导入订阅或节点链接"
                            enlarged -> "使用当前节点"
                            else -> "使用下方选中的节点"
                        },
                        color = Color(0xFFF0E9FF), fontSize = 13.sp, lineHeight = 18.sp,
                    )
                }
                ConnectionButton(needsImport, connected, busy, pressed, compact = enlarged || shortScreen)
            }
            LinePicker(onOpenNodes, onQuickImport)
        }
    }
}

@Composable
private fun LinePicker(onOpenNodes: () -> Unit, onQuickImport: (ImportAction) -> Unit) {
    val node = Runtime.activeNode()
    val colors = MaterialTheme.colorScheme
    val ext = LocalSuperVpnColors.current
    if (node == null && !Runtime.connected) {
        Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(
                onClick = { onQuickImport(ImportAction.Paste) }, modifier = Modifier.weight(1f), enabled = !Runtime.busy,
                contentPadding = PaddingValues(4.dp),
            ) {
                Icon(AppIcons.Copy, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("粘贴链接")
            }
            VerticalDivider(Modifier.height(18.dp), color = ext.divider)
            TextButton(
                onClick = { onQuickImport(ImportAction.File) }, modifier = Modifier.weight(1f), enabled = !Runtime.busy,
                contentPadding = PaddingValues(4.dp),
            ) {
                Icon(AppIcons.Subscriptions, null, Modifier.size(19.dp))
                Spacer(Modifier.width(6.dp))
                Text("文件导入")
            }
        }
    } else {
        Row(
            Modifier.fillMaxWidth().pressClickable(enabled = !Runtime.busy, pressedScale = 0.985f, onClick = onOpenNodes)
                .padding(SectionGap),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val name = node?.name ?: Runtime.connectedNodeName ?: "当前节点已移除"
            Box(
                Modifier.sizeIn(minWidth = 40.dp, minHeight = 40.dp).background(colors.primaryContainer, RoundedCornerShape(CardRadius)),
                contentAlignment = Alignment.Center,
            ) {
                Text(NodePresentation.regionCode(name), fontWeight = FontWeight.Bold, fontSize = 14.sp, color = colors.primary)
            }
            val delay = node?.let { Runtime.latencies[it.id]?.delayMs }
            val largeText = LocalDensity.current.fontScale > 1.15f
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(name, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                val source = node?.subscriptionId?.let { id -> Runtime.data.subscriptions.find { it.id == id }?.name }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        if (node == null) "原节点已移除" else "${node.protocol.uppercase()}  ·  ${source ?: "手动导入"}",
                        Modifier.weight(1f), color = colors.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.sp,
                    )
                    if (largeText && delay != null) Latency(delay)
                }
            }
            if (!largeText && delay != null) Latency(delay)
            Icon(AppIcons.ChevronRight, "选择节点", Modifier.size(18.dp), tint = colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun Latency(delay: Int) {
    val ext = LocalSuperVpnColors.current
    val color = when (NodePresentation.latencyTier(delay)) {
        "good" -> ext.success
        "medium" -> ext.warning
        else -> ext.danger
    }
    Text("$delay ms", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = color)
}

@Composable
private fun ConnectionButton(needsImport: Boolean, connected: Boolean, busy: Boolean, pressed: Boolean, compact: Boolean) {
    val scale by animateFloatAsState(
        if (busy) 0.9f else if (pressed) 0.94f else 1f,
        tween(if (pressed) 110 else 230), label = "连接按钮",
    )
    val size = if (compact) 80.dp else 96.dp
    Box(Modifier.size(size).graphicsLayer { scaleX = scale; scaleY = scale }, contentAlignment = Alignment.Center) {
        Box(Modifier.fillMaxSize().border(1.dp, Color.White.copy(alpha = 0.22f), CircleShape))
        Box(Modifier.size(size * 0.875f).background(Color.White.copy(alpha = 0.18f), CircleShape))
        if (busy) CircularProgressIndicator(Modifier.size(size * 0.83f), color = Color.White, strokeWidth = 2.dp)
        Box(
            Modifier.size(size * 0.7f).background(Color.White, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            AnimatedContent(
                targetState = when {
                    needsImport -> AppIcons.Plus
                    connected -> AppIcons.Stop
                    else -> AppIcons.Power
                },
                transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(120)) }, label = "连接图标",
            ) { icon ->
                Icon(icon, null, Modifier.size(size * 0.36f), tint = if (icon == AppIcons.Stop) Color(0xFF245F86) else Purple)
            }
        }
    }
}

@Composable
private fun ConnectionTimer() {
    val since = Runtime.connectedSince
    var time by remember(since) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(since) {
        while (true) {
            time = System.currentTimeMillis()
            delay(1000)
        }
    }
    val duration = NodePresentation.formatDuration((time - since) / 1000L)
    BoxWithConstraints {
        // Keep long sessions readable on a single line beside the power button.
        val limit = with(LocalDensity.current) { (maxWidth / (duration.length * 0.63f)).toSp() }
        Text(
            duration, fontSize = if (limit < 26.sp) limit else 26.sp, maxLines = 1, letterSpacing = 0.sp,
            fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, color = Color.White,
        )
    }
}

private data class Mode(val id: String, val title: String, val description: String, val icon: ImageVector)

private val modes = listOf(
    Mode("rule", "规则", "按网站分流", AppIcons.Routing),
    Mode("global", "全局", "统一代理", AppIcons.Globe),
    Mode("direct", "直连", "不走代理", AppIcons.Speed),
)

@Composable
private fun ModePanel(onOpenTool: (ToolDestination) -> Unit) {
    val showDetail = LocalDensity.current.fontScale <= 1.2f && LocalConfiguration.current.screenHeightDp >= 480
    Column {
        Row(
            Modifier.fillMaxWidth().padding(start = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                if (Runtime.modeBusy) "正在切换" else "代理模式",
                Modifier.weight(1f), fontWeight = FontWeight.SemiBold, fontSize = 16.sp,
            )
            TextButton(
                onClick = { onOpenTool(ToolDestination.SpeedTest) },
                contentPadding = PaddingValues(horizontal = 4.dp),
            ) {
                Icon(AppIcons.Gauge, null, Modifier.size(20.dp))
                Spacer(Modifier.width(4.dp))
                Text("网络测速", fontSize = 13.sp)
            }
        }
        Row(
            Modifier.fillMaxWidth().height(IntrinsicSize.Min).selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(SectionGap),
        ) {
            modes.forEach { mode ->
                ModeChoice(
                    mode, selected = Runtime.effectiveMode == mode.id,
                    showDetail = showDetail, modifier = Modifier.weight(1f).fillMaxHeight(),
                )
            }
        }
    }
}

@Composable
private fun ModeChoice(mode: Mode, selected: Boolean, showDetail: Boolean, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(CardRadius)
    val progress by animateFloatAsState(if (selected) 1f else 0f, tween(180), label = "模式选中")
    val accent = lerp(colors.onSurfaceVariant, colors.primary, progress)
    Column(
        modifier.clip(shape).pressSelectable(
            selected = selected, enabled = !Runtime.busy && !Runtime.modeBusy, pressedScale = 0.955f,
            onClick = { Runtime.setOutboundMode(mode.id) },
        )
            .background(lerp(colors.surface, colors.primaryContainer, progress), shape)
            .border((1f + 0.5f * progress).dp, lerp(colors.outline, colors.primary, progress), shape)
            .padding(horizontal = 10.dp, vertical = SectionGap),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Icon(mode.icon, null, Modifier.size(26.dp), tint = accent)
            androidx.compose.animation.AnimatedVisibility(
                selected, Modifier.align(Alignment.TopEnd),
                enter = fadeIn(tween(130)) + scaleIn(tween(185), initialScale = 0.55f),
                exit = fadeOut(tween(85)) + scaleOut(tween(100), targetScale = 0.75f),
            ) {
                Icon(
                    AppIcons.Check, null,
                    Modifier.size(15.dp).background(colors.primary, CircleShape).padding(2.dp),
                    tint = colors.onPrimary,
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            mode.title, fontSize = 16.sp, fontWeight = FontWeight.SemiBold,
            color = lerp(colors.onSurface, colors.onPrimaryContainer, progress),
        )
        if (showDetail) {
            Spacer(Modifier.height(2.dp))
            Text(mode.description, fontSize = 12.sp, lineHeight = 17.sp, textAlign = TextAlign.Center, color = accent)
        }
    }
}

private data class Shortcut(
    val title: String,
    val value: String,
    val destination: ToolDestination,
    val warning: Boolean = false,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RoutingShortcuts(enabledRules: Int, onOpenTool: (ToolDestination) -> Unit) {
    val settings = Runtime.effectiveSettings
    val restricted = settings.perAppMode == "only" ||
        (settings.perAppMode == "bypass" && settings.perAppPackages.isNotEmpty())
    val connected = Runtime.connected
    val enabled = !Runtime.busy && !Runtime.modeBusy
    val ext = LocalSuperVpnColors.current
    var confirm by remember(Runtime.session, settings.perAppMode) { mutableStateOf(false) }
    val direct = Runtime.effectiveMode == "rule" && settings.defaultAction == "direct"
    val resolver = when {
        direct -> "默认直连"
        Runtime.effectiveMode == "direct" -> "直连 DNS"
        settings.nodeDns -> "节点解析"
        else -> "加密 DNS"
    }
    val shortcuts = listOf(
        Shortcut("网站分流", "启用 $enabledRules 条", ToolDestination.WebsiteRules),
        Shortcut("应用分流", if (restricted) settings.appScope() else "全部应用", ToolDestination.AccessControl, restricted),
        Shortcut("网络设置", resolver, ToolDestination.NetworkSettings, direct),
    )
    OutlinedCardBox(contentPadding = 0) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            // Use the rendered labels, including counts and the user's text scale, to choose the layout.
            val measurer = rememberTextMeasurer()
            val labelStyle = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold)
            val titleStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp)
            val stacked = with(LocalDensity.current) {
                val column = ((maxWidth - 2.dp) / shortcuts.size - 8.dp).roundToPx()
                shortcuts.any {
                    measurer.measure(it.value, labelStyle).size.width > column ||
                        measurer.measure(it.title, titleStyle).size.width + 14.dp.roundToPx() > column
                }
            }
            FlowRow(Modifier.fillMaxWidth(), maxItemsInEachRow = if (stacked) 1 else Int.MAX_VALUE) {
                shortcuts.forEachIndexed { index, item ->
                    if (index > 0) {
                        if (stacked) HorizontalDivider(Modifier.padding(horizontal = SectionGap), color = ext.divider)
                        else VerticalDivider(Modifier.align(Alignment.CenterVertically).height(32.dp), color = ext.divider)
                    }
                    val clickable = enabled || item.destination == ToolDestination.WebsiteRules
                    FlowRow(
                        Modifier.weight(1f).heightIn(min = 48.dp)
                            .pressClickable(enabled = clickable) { onOpenTool(item.destination) }
                            .padding(
                                horizontal = if (stacked) SectionGap else 4.dp,
                                vertical = if (stacked) 8.dp else 14.dp,
                            ),
                        maxItemsInEachRow = if (stacked) 2 else 1,
                        horizontalArrangement = if (stacked) Arrangement.SpaceBetween else Arrangement.Center,
                        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
                    ) {
                        Row(Modifier.align(Alignment.CenterVertically), verticalAlignment = Alignment.CenterVertically) {
                            Text(item.title, style = titleStyle, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Icon(AppIcons.ChevronRight, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text(
                            item.value, Modifier.align(Alignment.CenterVertically), style = labelStyle,
                            color = if (item.warning) ext.warning else MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }
        if (restricted) {
            HorizontalDivider(Modifier.padding(horizontal = SectionGap), color = ext.divider)
            Row(Modifier.fillMaxWidth().padding(start = SectionGap, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(AppIcons.Info, null, Modifier.size(16.dp), tint = ext.warning)
                Spacer(Modifier.width(6.dp))
                Text(
                    if (LocalDensity.current.fontScale > 1.5f) "部分应用" else "仅接管部分应用",
                    Modifier.weight(1f), fontSize = 13.sp, color = ext.warning,
                )
                TextButton(onClick = { confirm = true }, enabled = enabled) { Text("改为全部", fontSize = 13.sp) }
            }
        }
    }
    if (confirm) ToolConfirmation(
        "切换到全部应用？",
        "目前${settings.appScope()}。切换后，除 SuperVPN 自身外的应用都会按出站模式联网。已选名单会保留。" +
            if (connected) "确认后将重新连接。" else "",
        if (connected) "切换并重连" else "切换到全部应用",
        onDismiss = { confirm = false },
    ) {
        confirm = false
        Runtime.setPerAppConfig("all", Runtime.data.settings.perAppPackages)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TrafficPanel() {
    val colors = LocalSuperVpnColors.current
    val available = Runtime.telemetryAvailable
    val stacked = LocalDensity.current.fontScale > 1.15f || LocalConfiguration.current.screenWidthDp < 340
    OutlinedCardBox(contentPadding = 0) {
        Row(
            Modifier.fillMaxWidth().padding(SectionGap),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("实时流量", style = MaterialTheme.typography.titleMedium)
            if (available) Text("近 30 秒", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.weight(1f))
            Text(if (Runtime.effectiveSettings.ipv6Enabled) "双栈" else "IPv4", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        FlowRow(
            Modifier.fillMaxWidth().padding(horizontal = SectionGap),
            horizontalArrangement = Arrangement.spacedBy(SectionGap),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            maxItemsInEachRow = if (stacked) 1 else 2,
        ) {
            TrafficMetric(
                Modifier.weight(1f), AppIcons.ArrowDown, "下载", colors.downloadAccent,
                Runtime.downSpeed, Runtime.totalDown, stacked,
            )
            TrafficMetric(
                Modifier.weight(1f), AppIcons.ArrowUp, "上传", colors.uploadAccent,
                Runtime.upSpeed, Runtime.totalUp, stacked,
            )
        }
        if (available) {
            TrafficChart(Runtime.speedHistory.toList())
        } else {
            Text(
                "等待流量数据…", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(SectionGap),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TrafficMetric(
    modifier: Modifier, icon: ImageVector, title: String, color: Color, rate: Long, bytes: Long, stacked: Boolean,
) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val speed = if (Runtime.telemetryAvailable) NodePresentation.formatSpeed(rate) else "— B/s"
    FlowRow(
        modifier, horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(3.dp),
        maxItemsInEachRow = if (stacked) 2 else 1,
    ) {
        Row(
            Modifier.align(Alignment.CenterVertically), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(icon, title, Modifier.size(18.dp), tint = color)
            Text(buildAnnotatedString {
                withStyle(SpanStyle(fontSize = if (stacked) 18.sp else 20.sp, fontWeight = FontWeight.Bold)) {
                    append(speed.substringBefore(' '))
                }
                withStyle(SpanStyle(fontSize = 12.sp, color = muted)) { append(" " + speed.substringAfter(' ')) }
            }, lineHeight = 24.sp)
        }
        Text(
            "累计$title ${NodePresentation.formatBytes(bytes)}", Modifier.align(Alignment.CenterVertically),
            fontSize = 12.sp, color = muted,
        )
    }
}

@Composable
private fun TrafficChart(samples: List<TrafficSample>) {
    val colors = LocalSuperVpnColors.current
    Canvas(Modifier.fillMaxWidth().height(66.dp).padding(start = SectionGap, top = 8.dp, end = SectionGap, bottom = SectionGap)) {
        if (samples.size < 2) return@Canvas
        val max = samples.maxOf { maxOf(it.upBytesPerSec, it.downBytesPerSec) }.coerceAtLeast(1024L).toFloat()
        val step = size.width / 29f
        val bottom = size.height - 1.dp.toPx()
        for (i in 0..2) {
            val y = bottom * i / 2
            drawLine(colors.divider, Offset(0f, y), Offset(size.width, y), 1.dp.toPx())
        }
        fun drawSeries(color: Color, value: (TrafficSample) -> Long) {
            val path = Path()
            samples.forEachIndexed { index, sample ->
                val y = bottom - value(sample) / max * bottom * 0.94f
                val x = (30 - samples.size + index) * step
                if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(path, color, style = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round))
            path.lineTo(size.width, bottom)
            path.lineTo((30 - samples.size) * step, bottom)
            path.close()
            drawPath(path, Brush.verticalGradient(listOf(color.copy(alpha = 0.20f), Color.Transparent)))
        }
        drawSeries(colors.downloadAccent) { it.downBytesPerSec }
        drawSeries(colors.uploadAccent) { it.upBytesPerSec }
    }
}
