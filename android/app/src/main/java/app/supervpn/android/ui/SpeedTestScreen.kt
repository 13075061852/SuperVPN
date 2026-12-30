package app.supervpn.android.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.supervpn.android.data.Node
import app.supervpn.android.data.NodePresentation
import app.supervpn.android.data.Runtime
import app.supervpn.android.data.SpeedTestProgress
import app.supervpn.android.data.SpeedTestResult
import app.supervpn.android.data.SpeedTester
import app.supervpn.android.data.safeMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

private const val MB = 1024L * 1024L
private val testSizes = listOf(5L * MB to "5 MB", 10L * MB to "10 MB", 25L * MB to "25 MB")

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun SpeedTestScreen(
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    val data = Runtime.data
    val mode = Runtime.effectiveMode
    val useProxy = Runtime.connected && mode != "direct"
    val session = Runtime.session
    val busy = Runtime.busy || Runtime.modeBusy
    val nodeName = if (useProxy) Runtime.connectedNodeName else null
    val path = when {
        !useProxy -> "本机直连"
        mode == "global" -> "全局代理"
        else -> "规则模式"
    }

    var target by remember { mutableLongStateOf(10L * MB) }
    var job by remember { mutableStateOf<Job?>(null) }
    var progress by remember { mutableStateOf<SpeedTestProgress?>(null) }
    var stopping by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val running = job != null
    val last = Runtime.lastSpeedTest
    var batch by remember { mutableStateOf<Job?>(null) }
    var tested by remember { mutableIntStateOf(0) }
    var switchTo by remember { mutableStateOf<Node?>(null) }

    // A pending transfer may finish after the tunnel is disconnected. Never label its
    // measurements as belonging to the new session or write them to the TCP ranking.
    fun routeChanged() = Runtime.session != session || Runtime.effectiveMode != mode ||
        Runtime.busy || Runtime.modeBusy || (Runtime.connected && Runtime.effectiveMode != "direct") != useProxy

    LaunchedEffect(session, mode, busy, useProxy) {
        if (job != null && !stopping) {
            stopping = true
            message = "连接状态已变，本轮测速已取消"
            job?.cancel()
        }
    }

    fun startTest() {
        if (job != null || Runtime.testingAll || routeChanged()) return
        stopping = false
        message = null
        progress = SpeedTestProgress(phase = "latency", totalTargetBytes = target)
        val operation = scope.launch(start = CoroutineStart.LAZY) {
            val currentJob = coroutineContext.job
            try {
                val result = SpeedTester.runDownloadTest(useProxy, nodeName, target) { sample ->
                    scope.launch {
                        if (job === currentJob && currentJob.isActive) progress = sample
                    }
                }
                if (routeChanged()) {
                    message = "连接状态已变，本轮数据已丢弃"
                    return@launch
                }
                Runtime.lastSpeedTest = result
                if (result.error == null) {
                    Runtime.appendLog("网络测速完成（$path），平均 ${NodePresentation.formatMbps(result.averageBytesPerSec)}，" +
                        "峰值 ${NodePresentation.formatMbps(result.peakBytesPerSec)}")
                } else {
                    Runtime.appendLog("网络测速失败：${result.error}", level = "warn")
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                message = "测速中断，请检查网络后重试"
                Runtime.appendLog("网络测速中断", level = "warn")
            } finally {
                progress = null
                stopping = false
                job = null
            }
        }
        job = operation
        operation.start()
    }

    val latencies = Runtime.latencies.toMap()
    val ranked = remember(data.nodes, latencies) {
        data.nodes.mapNotNull { node ->
            val result = latencies[node.id]
            val delay = result?.delayMs
            if (result?.status == "ok" && delay != null && !result.isRealProxy) node to delay else null
        }.sortedBy { it.second }.take(8)
    }

    Column(Modifier.fillMaxSize()) {
        Column(Modifier.padding(start = SectionGap, end = SectionGap, top = 6.dp)) {
            val badge = when {
                busy -> "切换中"
                LocalDensity.current.fontScale <= 1.5f -> path
                !useProxy -> "直连"
                mode == "global" -> "全局"
                else -> "规则"
            }
            PageTopBar(title = "网络测速", badge = badge, onBack = onBack)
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
                SpeedTestPanel(progress, last) {
                    if (!running && last?.error != null) {
                        Text(
                            safeMessage(last.error).take(160), fontSize = 13.sp, color = colors.error,
                            modifier = Modifier.padding(bottom = 8.dp),
                        )
                    }
                    Text(
                        text = when {
                            busy -> "正在切换连接，请稍候"
                            !useProxy -> "测速将通过本机直连网络下载数据"
                            else -> "本次 · $path · ${nodeName ?: "当前连接"}"
                        },
                        fontSize = 13.sp, color = colors.onSurfaceVariant,
                        maxLines = 2, overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(8.dp))
                    ToolChoices(testSizes, target, enabled = !running) { target = it }
                    Spacer(Modifier.height(SectionGap))
                    val buttonTint by animateColorAsState(
                        if (running) colors.error else colors.primary, tween(200), label = "测速按钮",
                    )
                    val interaction = remember { MutableInteractionSource() }
                    Button(
                        onClick = {
                            if (running) {
                                stopping = true
                                message = "已取消本轮测速"
                                job?.cancel()
                            } else startTest()
                        },
                        enabled = !stopping && (running || (!Runtime.testingAll && !busy)),
                        shape = RoundedCornerShape(CardRadius),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = buttonTint,
                            contentColor = if (running) colors.onError else colors.onPrimary,
                        ),
                        interactionSource = interaction,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).pressFeedback(interaction),
                    ) {
                        Crossfade(running, animationSpec = tween(140), label = "测速操作") {
                            Icon(if (it) AppIcons.Stop else AppIcons.Play, null, modifier = Modifier.size(18.dp))
                        }
                        Spacer(Modifier.width(6.dp))
                        Text(
                            when {
                                stopping -> "正在停止…"
                                running -> "停止测速"
                                last?.error != null -> "重试测速"
                                else -> "开始测速"
                            },
                            fontWeight = FontWeight.Medium,
                        )
                    }
                    if (!running) message?.let {
                        Text(it, fontSize = 13.sp, color = colors.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
                    }
                }
            }
            if (progress != null || last != null) item { SpeedMetrics(progress, last) }

            stickyHeader {
                Row(
                    Modifier.fillMaxWidth().background(colors.background).padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("节点延迟排行", style = MaterialTheme.typography.titleMedium)
                        Text(
                            if (batch != null) "已测 $tested / ${data.nodes.size}" else "仅比较 TCP 延迟 · 前 8 名",
                            fontSize = 12.sp, color = colors.onSurfaceVariant,
                        )
                    }
                    OutlinedButton(
                        onClick = {
                            if (batch != null) {
                                batch?.cancel()
                            } else if (!Runtime.testingAll) {
                                tested = 0
                                val operation = scope.launch(start = CoroutineStart.LAZY) {
                                    try {
                                        measureNodeLatencies(data.nodes) { tested = it }
                                    } finally {
                                        batch = null
                                    }
                                }
                                batch = operation
                                operation.start()
                            }
                        },
                        enabled = batch != null || (!running && !Runtime.testingAll && data.nodes.isNotEmpty() && !busy),
                        shape = RoundedCornerShape(CardRadius),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Icon(if (batch == null) AppIcons.Speed else AppIcons.Stop, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(if (batch != null) "停止" else "批量测延迟", fontSize = 13.sp)
                    }
                }
            }
            if (ranked.isEmpty()) {
                item {
                    OutlinedCardBox {
                        Text(
                            when {
                                data.nodes.isEmpty() -> "从「节点」或「订阅」导入线路后，可比较连接延迟。"
                                Runtime.testingAll -> "正在检测节点…"
                                data.nodes.all { latencies[it.id]?.status == "failed" } -> "没有可用的测速结果，请检查网络后重试。"
                                else -> "点按「批量测延迟」检测所有节点。"
                            },
                            fontSize = 13.sp, color = colors.onSurfaceVariant,
                        )
                    }
                }
            } else {
                itemsIndexed(ranked, key = { _, row -> row.first.id }) { index, (node, delay) ->
                    RankedNode(
                        index + 1, node, delay,
                        enabled = !busy && !running && !Runtime.testingAll,
                    ) {
                        if (Runtime.connected && node.id != Runtime.connectedNodeId) switchTo = node
                        else if (node.id != data.settings.selectedNodeId) Runtime.selectNode(node.id)
                    }
                }
            }
        }
    }

    switchTo?.let { node ->
        ToolConfirmation(
            "切换节点？", "将使用「${node.name}」重新连接，当前连接会短暂中断。", "切换",
            onDismiss = { switchTo = null },
        ) {
            if (!busy && Runtime.connected) Runtime.selectNode(node.id)
            switchTo = null
        }
    }
}

@Composable
private fun SpeedTestPanel(
    progress: SpeedTestProgress?,
    last: SpeedTestResult?,
    controls: @Composable () -> Unit,
) {
    val wide = LocalConfiguration.current.screenWidthDp >= 600 && LocalDensity.current.fontScale <= 1.2f
    OutlinedCardBox(contentPadding = 0) {
        if (wide) {
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                SpeedReadout(progress, last, Modifier.weight(0.9f).fillMaxHeight())
                Column(Modifier.weight(1.1f).padding(SectionGap)) { controls() }
            }
        } else {
            SpeedReadout(progress, last, Modifier.fillMaxWidth())
            Column(Modifier.fillMaxWidth().padding(SectionGap)) { controls() }
        }
    }
}

@Composable
private fun SpeedReadout(progress: SpeedTestProgress?, last: SpeedTestResult?, modifier: Modifier) {
    val bps = progress?.currentBytesPerSec ?: last?.averageBytesPerSec
    val failed = progress == null && last?.error != null
    val source = if (last?.viaProxy == true) last.nodeName ?: "经内核" else "本机直连"
    val enlarged = LocalDensity.current.fontScale > 1.35f
    val separator = if (enlarged) "\n" else " · "
    val status = when {
        progress?.phase == "latency" -> "正在测量往返延迟…"
        progress != null -> "实时下载速度"
        last == null -> "下载速度"
        failed -> "上次测速失败$separator$source"
        else -> "上次平均 · ${NodePresentation.formatRelativeTime(last.timestamp)}$separator$source"
    }
    Box(modifier.connectionBackdrop(), contentAlignment = Alignment.Center) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    status, style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp, lineBreak = LineBreak.Heading),
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                    color = Color.White,
                )
                Text(
                    if (bps == null || bps == 0L) "— Mbps" else NodePresentation.formatMbps(bps),
                    fontSize = if (enlarged) 22.sp else 28.sp, fontWeight = FontWeight.Bold, color = Color.White,
                )
            }
            if (!enlarged) {
                Box(
                    Modifier.size(48.dp).background(Color.White.copy(alpha = 0.18f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(AppIcons.Gauge, null, modifier = Modifier.size(30.dp), tint = Color.White)
                }
            }
        }
        if (progress != null) {
            val fraction by animateFloatAsState(progress.progress.coerceIn(0f, 1f), tween(180), label = "测速进度")
            LinearProgressIndicator(
                progress = { fraction }, color = Color.White, trackColor = Color.White.copy(alpha = 0.2f),
                modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(4.dp),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SpeedMetrics(progress: SpeedTestProgress?, last: SpeedTestResult?) {
    val latency = if (progress != null) progress.latencyMs else last?.latencyMs
    val jitter = if (progress != null) progress.jitterMs else last?.jitterMs
    val average = progress?.averageBytesPerSec ?: last?.averageBytesPerSec ?: 0L
    val peak = progress?.peakBytesPerSec ?: last?.peakBytesPerSec ?: 0L
    val bytes = progress?.downloadedBytes ?: last?.downloadedBytes ?: 0L
    val points = progress?.speedPoints ?: last?.speedPoints.orEmpty()
    OutlinedCardBox {
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(
                if (progress != null) "本次测速" else "上次测速",
                modifier = Modifier.align(Alignment.CenterVertically), style = MaterialTheme.typography.titleMedium,
            )
            if (bytes > 0L) {
                Text(
                    "已下载 ${NodePresentation.formatBytes(bytes)}", Modifier.align(Alignment.CenterVertically), fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        // Keep the stop button stationary as the first samples arrive.
        if (points.isNotEmpty()) {
            SpeedCurveCanvas(
                points = points, lineColor = LocalSuperVpnColors.current.downloadAccent,
                guideColor = MaterialTheme.colorScheme.outline, modifier = Modifier.fillMaxWidth().height(60.dp),
            )
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            MetricBox("HTTP 往返延迟", latency?.let { "$it ms" } ?: "—", Modifier.weight(1f))
            MetricBox("抖动", jitter?.let { "$it ms" } ?: "—", Modifier.weight(1f))
        }
        HorizontalDivider(Modifier.padding(vertical = 10.dp), color = LocalSuperVpnColors.current.divider)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            MetricBox("平均下载", if (average > 0L) NodePresentation.formatMbps(average) else "—", Modifier.weight(1f))
            MetricBox("峰值速度", if (peak > 0L) NodePresentation.formatMbps(peak) else "—", Modifier.weight(1f))
        }
    }
}

@Composable
private fun MetricBox(title: String, value: String, modifier: Modifier) {
    Column(modifier) {
        Text(title, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun RankedNode(rank: Int, node: Node, delay: Int, enabled: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val ext = LocalSuperVpnColors.current
    val active = Runtime.connected && Runtime.connectedNodeId == node.id
    val selected = Runtime.data.settings.selectedNodeId == node.id
    val tint by animateColorAsState(
        if (selected) colors.primaryContainer else colors.surface, tween(180), label = "选中节点",
    )
    val tierColor = when (NodePresentation.latencyTier(delay)) {
        "good" -> ext.success
        "medium" -> ext.warning
        else -> ext.danger
    }
    OutlinedCardBox(
        modifier = Modifier.clip(RoundedCornerShape(CardRadius))
            .pressClickable(enabled = enabled, onClickLabel = "选择节点", pressedScale = 0.985f, onClick = onClick),
        containerColor = tint,
        borderColor = if (selected) colors.primary else colors.outline,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                Modifier.sizeIn(minWidth = 28.dp, minHeight = 28.dp)
                    .background(if (selected) colors.primary else colors.surfaceVariant, RoundedCornerShape(CardRadius)),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    rank.toString(), color = if (selected) colors.onPrimary else colors.onSurfaceVariant,
                    fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                )
            }
            Column(Modifier.weight(1f)) {
                Text(
                    node.name, fontSize = 14.sp, fontWeight = FontWeight.Medium,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                val suffix = when {
                    active -> " · 已连接"
                    selected -> " · 已选"
                    else -> ""
                }
                Text("${node.protocol}$suffix", fontSize = 12.sp, color = colors.onSurfaceVariant)
            }
            Text("$delay ms", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = tierColor)
        }
    }
}

@Composable
private fun SpeedCurveCanvas(
    points: List<Long>,
    lineColor: Color,
    guideColor: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        if (!w.isFinite() || !h.isFinite() || w <= 1f || h <= 1f) return@Canvas

        listOf(0.2f, 0.58f, 0.94f).forEach { frac ->
            drawLine(
                color = guideColor.copy(alpha = 0.45f),
                start = Offset(0f, h * frac),
                end = Offset(w, h * frac),
                strokeWidth = 1f,
            )
        }

        val data = points
        if (data.isEmpty()) return@Canvas
        val maxVal = data.maxOrNull()?.coerceAtLeast(100_000L)?.toFloat() ?: 100_000f
        if (data.size == 1) {
            drawCircle(lineColor, 3.dp.toPx(), Offset(w * 0.5f, h * 0.94f - (data.first() / maxVal) * h * 0.78f))
            return@Canvas
        }
        val stepX = w / (data.size - 1)

        val strokePath = Path()
        val fillPath = Path()
        data.forEachIndexed { i, value ->
            val x = i * stepX
            val y = h * 0.94f - (value / maxVal) * (h * 0.78f)
            if (i == 0) {
                strokePath.moveTo(x, y)
                fillPath.moveTo(x, h * 0.94f)
                fillPath.lineTo(x, y)
            } else {
                strokePath.lineTo(x, y)
                fillPath.lineTo(x, y)
            }
        }
        fillPath.lineTo(w, h * 0.94f)
        fillPath.close()

        drawPath(
            path = fillPath,
            brush = Brush.verticalGradient(listOf(lineColor.copy(alpha = 0.30f), lineColor.copy(alpha = 0.02f))),
        )
        drawPath(
            path = strokePath,
            color = lineColor,
            style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round),
        )
    }
}
