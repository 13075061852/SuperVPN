package app.supervpn.android.ui

import androidx.compose.animation.AnimatedContent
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
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.platform.LocalDensity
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
            item { ModePanel(enabledRules, onOpenTool) }
            item { TrafficPanel { onOpenTool(ToolDestination.SpeedTest) } }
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
    val node = Runtime.activeNode()
    val ext = LocalSuperVpnColors.current
    val label = when {
        busy -> Runtime.status
        connected -> "断开连接"
        needsImport -> "导入节点或订阅"
        else -> "点击连接"
    }
    val endColor by animateColorAsState(
        if (connected) Color(0xFF245F86) else Color(0xFF8356EC), tween(320), label = "连接底色",
    )
    Surface(
        shape = RoundedCornerShape(CardRadius), color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column {
            Row(
                Modifier.fillMaxWidth()
                    .background(Brush.linearGradient(listOf(Color(0xFF44249D), Color(0xFF6237CA), endColor)))
                    .clipToBounds()
                    .drawWithCache {
                        // Thin contour lines are decorative and unrelated to the real traffic plot.
                        val path = Path()
                        val w = size.width
                        val h = size.height
                        repeat(17) { index ->
                            val t = index / 16f
                            path.moveTo(-0.1f * w, (0.8f + t * 0.53f) * h)
                            path.cubicTo(0.38f * w, (1.46f - 0.19f * t) * h,
                                (0.53f + 0.16f * t) * w, (-0.32f + t * 0.81f) * h, 1.14f * w, (0.21f + t * 0.47f) * h)
                        }
                        val style = Stroke(width = 0.85.dp.toPx())
                        onDrawBehind { drawPath(path, Color.White.copy(alpha = 0.115f), style = style) }
                    }
                    .clickable(
                        interactionSource = interaction, indication = null,
                        enabled = !busy && (connected || !Runtime.modeBusy),
                        role = Role.Button, onClickLabel = label, onClick = onAction,
                    )
                    .padding(horizontal = 18.dp, vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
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
                            }, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 25.sp,
                        )
                    }
                    Text(
                        when {
                            busy -> "正在更新 VPN 服务"
                            connected -> label
                            needsImport -> "导入订阅或节点链接"
                            else -> "使用下方选中的节点"
                        },
                        color = Color(0xFFF0E9FF), fontSize = 13.sp, lineHeight = 18.sp,
                    )
                }
                ConnectionButton(needsImport, connected, busy, pressed)
            }
            if (needsImport) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        onClick = { onQuickImport(ImportAction.Paste) }, modifier = Modifier.weight(1f), enabled = !busy,
                        contentPadding = PaddingValues(4.dp),
                    ) {
                        Icon(AppIcons.Copy, null, Modifier.size(17.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("粘贴链接", fontSize = 14.sp)
                    }
                    VerticalDivider(Modifier.height(18.dp), color = ext.divider)
                    TextButton(
                        onClick = { onQuickImport(ImportAction.File) }, modifier = Modifier.weight(1f), enabled = !busy,
                        contentPadding = PaddingValues(4.dp),
                    ) {
                        Icon(AppIcons.Subscriptions, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("从文件导入", fontSize = 14.sp)
                    }
                }
            } else if (node != null || connected) {
                Row(
                    Modifier.fillMaxWidth().clickable(enabled = !busy, onClick = onOpenNodes)
                        .padding(horizontal = 12.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val name = node?.name ?: Runtime.connectedNodeName ?: "当前节点已移除"
                    Box(
                        Modifier.size(40.dp).background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(CardRadius)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(NodePresentation.regionCode(name), fontWeight = FontWeight.Bold, fontSize = 14.sp, color = MaterialTheme.colorScheme.primary)
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(name, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                        val source = node?.subscriptionId?.let { id -> Runtime.data.subscriptions.find { it.id == id }?.name }
                        Text(
                            if (node == null) "原节点已移除" else "${node.protocol.uppercase()}  ·  ${source ?: "手动导入"}",
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 12.sp,
                        )
                    }
                    val delay = node?.let { Runtime.latencies[it.id]?.delayMs }
                    if (delay != null) {
                        Text("$delay ms", fontSize = 12.sp, color = when (NodePresentation.latencyTier(delay)) {
                            "good" -> ext.success
                            "medium" -> ext.warning
                            else -> ext.danger
                        })
                    }
                    Icon(AppIcons.ChevronRight, "选择节点", Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun ConnectionButton(needsImport: Boolean, connected: Boolean, busy: Boolean, pressed: Boolean) {
    val scale by animateFloatAsState(
        if (busy) 0.9f else if (pressed) 0.94f else 1f,
        tween(if (pressed) 110 else 230), label = "连接按钮",
    )
    Box(Modifier.size(96.dp).graphicsLayer { scaleX = scale; scaleY = scale }, contentAlignment = Alignment.Center) {
        Box(Modifier.fillMaxSize().border(1.dp, Color.White.copy(alpha = 0.22f), CircleShape))
        Box(Modifier.size(84.dp).background(Color.White.copy(alpha = 0.18f), CircleShape))
        if (busy) CircularProgressIndicator(Modifier.size(80.dp), color = Color.White, strokeWidth = 2.dp)
        Box(
            Modifier.size(66.dp).background(Color.White, CircleShape),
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
                Icon(icon, null, Modifier.size(33.dp), tint = if (icon == AppIcons.Stop) Color(0xFF245F86) else Purple)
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
    Text(
        NodePresentation.formatDuration((time - since) / 1000L),
        fontSize = if (LocalDensity.current.fontScale > 1.2f) 20.sp else 26.sp,
        fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, color = Color.White,
    )
}

private val modes = listOf("rule" to "规则", "global" to "全局", "direct" to "直连")

@Composable
private fun ModePanel(enabledRules: Int, onOpenTool: (ToolDestination) -> Unit) {
    val selected = Runtime.effectiveMode
    val index = modes.indexOfFirst { it.first == selected }.coerceAtLeast(0)
    val position by animateFloatAsState(index.toFloat(), tween(230), label = "模式滑块")
    OutlinedCardBox(contentPadding = 0) {
        Header(
            title = "出站模式", action = if (Runtime.modeBusy) "正在切换" else "分流规则 · $enabledRules",
            onAction = { onOpenTool(ToolDestination.WebsiteRules) },
        )
        BoxWithConstraints(
            Modifier.padding(start = 12.dp, end = 12.dp).fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(CardRadius)).padding(3.dp),
        ) {
            val thumbWidth = maxWidth / modes.size
            Box(Modifier.matchParentSize()) {
                Box(
                    Modifier.offset { IntOffset((thumbWidth * position).roundToPx(), 0) }.width(thumbWidth).fillMaxHeight()
                        .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(8.dp)),
                )
            }
            Row(Modifier.selectableGroup()) {
                modes.forEach { (id, title) ->
                    val active = id == selected
                    val color by animateColorAsState(
                        if (active) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                        tween(180), label = "模式文字",
                    )
                    Box(
                        Modifier.weight(1f).heightIn(min = 42.dp).clip(RoundedCornerShape(8.dp))
                            .selectable(
                                selected = active, enabled = !Runtime.busy && !Runtime.modeBusy,
                                role = Role.RadioButton, onClick = { Runtime.setOutboundMode(id) },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(title, fontSize = 14.sp, color = color, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
        AppScopeRow(onOpenTool)
    }
}

@Composable
private fun AppScopeRow(onOpenTool: (ToolDestination) -> Unit) {
    val settings = Runtime.effectiveSettings
    val restricted = settings.perAppMode != "all"
    val connected = Runtime.connected
    val colors = MaterialTheme.colorScheme
    val ext = LocalSuperVpnColors.current
    val enabled = !Runtime.busy && !Runtime.modeBusy
    var confirm by remember(Runtime.session, settings.perAppMode) { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f).heightIn(min = 44.dp)
                .clickable(enabled = enabled, onClickLabel = "设置应用分流") { onOpenTool(ToolDestination.AccessControl) },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val family = if (settings.ipv6Enabled) "双栈" else "IPv4"
            Text(
                if (connected) "${settings.appScope()} · $family" else "应用分流 · ${settings.appScope()}",
                fontSize = 13.sp, lineHeight = 18.sp,
                color = if (restricted) ext.warning else colors.onSurfaceVariant,
            )
            Icon(AppIcons.ChevronRight, null, Modifier.size(16.dp), tint = colors.onSurfaceVariant)
        }
        if (restricted) {
            TextButton(onClick = { confirm = true }, enabled = enabled) { Text("改为全部", fontSize = 13.sp) }
        } else if (Runtime.effectiveMode == "rule" && settings.defaultAction == "direct") {
            TextButton(onClick = { onOpenTool(ToolDestination.NetworkSettings) }, enabled = enabled) {
                Text("默认直连", fontSize = 13.sp, color = ext.warning)
            }
        } else {
            TextButton(onClick = { onOpenTool(ToolDestination.NetworkSettings) }, enabled = enabled) {
                val resolver = when {
                    Runtime.effectiveMode == "direct" -> "直连 DNS"
                    settings.nodeDns -> "节点解析"
                    else -> "加密 DNS"
                }
                Text(resolver, fontSize = 13.sp)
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

@Composable
private fun Header(title: String, action: String, onAction: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
        TextButton(onClick = onAction, contentPadding = PaddingValues(horizontal = 8.dp)) {
            Text(action, fontSize = 13.sp)
            Spacer(Modifier.width(4.dp))
            Icon(AppIcons.ChevronRight, null, Modifier.size(15.dp))
        }
    }
}

@Composable
private fun TrafficPanel(onTest: () -> Unit) {
    val colors = LocalSuperVpnColors.current
    OutlinedCardBox(contentPadding = 0) {
        Header("实时流量", "网络测速", onTest)
        Row(Modifier.fillMaxWidth().padding(horizontal = SectionGap), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TrafficMetric(
                Modifier.weight(1f), AppIcons.ArrowDown, "下载", colors.downloadAccent,
                Runtime.downSpeed, Runtime.totalDown,
            )
            TrafficMetric(
                Modifier.weight(1f), AppIcons.ArrowUp, "上传", colors.uploadAccent,
                Runtime.upSpeed, Runtime.totalUp,
            )
        }
        if (Runtime.connected && !Runtime.telemetryAvailable) {
            Text(
                "等待流量数据…", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(12.dp),
            )
        } else if (Runtime.connected) {
            TrafficChart(Runtime.speedHistory.toList())
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("30 秒前", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("现在", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else Spacer(Modifier.height(14.dp))
    }
}

@Composable
private fun TrafficMetric(modifier: Modifier, icon: ImageVector, title: String, color: Color, rate: Long, bytes: Long) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Box(Modifier.size(20.dp).background(color.copy(alpha = 0.10f), CircleShape), contentAlignment = Alignment.Center) {
                Icon(icon, null, Modifier.size(15.dp), tint = color)
            }
            Text(title, fontSize = 13.sp, color = color, fontWeight = FontWeight.Medium)
        }
        val speed = if (Runtime.connected && !Runtime.telemetryAvailable) "— B/s" else NodePresentation.formatSpeed(rate)
        val muted = MaterialTheme.colorScheme.onSurfaceVariant
        Text(buildAnnotatedString {
            withStyle(SpanStyle(fontSize = 22.sp, fontWeight = FontWeight.Bold)) { append(speed.substringBefore(' ')) }
            withStyle(SpanStyle(fontSize = 12.sp, color = muted)) { append(" " + speed.substringAfter(' ')) }
        }, lineHeight = 26.sp)
        Text("累计 ${NodePresentation.formatBytes(bytes)}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun TrafficChart(samples: List<TrafficSample>) {
    val colors = LocalSuperVpnColors.current
    Canvas(Modifier.fillMaxWidth().height(64.dp).padding(horizontal = SectionGap, vertical = 4.dp)) {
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
