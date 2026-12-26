package app.supervpn.android.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.os.PersistableBundle
import androidx.activity.compose.BackHandler
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.supervpn.android.data.LatencyResult
import app.supervpn.android.data.Node
import app.supervpn.android.data.NodePresentation
import app.supervpn.android.data.Runtime
import app.supervpn.android.data.SpeedTester
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
fun NodesScreen(
    initialGroupId: String? = null,
    onOpenImport: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val data = Runtime.data
    val gridState = rememberLazyGridState()
    var group by rememberSaveable(initialGroupId) { mutableStateOf(initialGroupId ?: ALL_NODES) }
    var searching by rememberSaveable(initialGroupId) { mutableStateOf(false) }
    var query by rememberSaveable(initialGroupId) { mutableStateOf("") }
    var twoColumns by rememberSaveable { mutableStateOf<Boolean?>(null) }
    var locate by remember { mutableStateOf(false) }
    var detailId by remember { mutableStateOf<String?>(null) }
    var switchId by remember { mutableStateOf<String?>(null) }
    var testJob by remember { mutableStateOf<Job?>(null) }
    var testTotal by remember { mutableIntStateOf(0) }
    var tested by remember { mutableIntStateOf(0) }
    var frozenResults by remember { mutableStateOf<Map<String, LatencyResult>?>(null) }
    val selectedId = Runtime.selectedNode()?.id
    val activeId = if (Runtime.connected) Runtime.connectedNodeId else null
    val sort = data.settings.sortNodesByLatency
    val hide = data.settings.hideUnavailableNodes

    val groups = remember(data.nodes, data.subscriptions) {
        buildList {
            add(ALL_NODES to "全部")
            add(FAVORITE_NODES to "收藏 ${data.nodes.count { it.favorite }}")
            if (data.nodes.any { it.subscriptionId == null }) add(MANUAL_NODES to "手动")
            data.subscriptions.forEach { add(it.id to it.name) }
        }
    }
    val validGroup = groups.firstOrNull { it.first == group }?.first ?: ALL_NODES
    val matches = remember(data.nodes, validGroup, query) { matchingNodes(data.nodes, validGroup, query) }
    // Keep rows in place while concurrent measurements finish, then sort just once.
    val results = frozenResults ?: Runtime.latencies.toMap()
    val visible = remember(matches, results, sort, hide, selectedId, activeId) {
        visibleNodes(matches, results, sort, hide, selectedId, activeId)
    }

    fun updateQuery(text: String) {
        query = text
        gridState.requestScrollToItem(0)
    }
    fun closeSearch() {
        searching = false
        updateQuery("")
    }
    fun test(nodes: List<Node>) {
        if (Runtime.testingAll || nodes.isEmpty()) return
        tested = 0
        testTotal = nodes.size
        testJob = scope.launch {
            frozenResults = Runtime.latencies.toMap()
            try {
                measureNodeLatencies(nodes) { tested = it }
            } finally {
                frozenResults = null
            }
        }
    }
    BackHandler(enabled = searching) { closeSearch() }
    LaunchedEffect(locate) {
        if (locate) {
            try {
                val target = visible.indexOfFirst { it.id == (activeId ?: selectedId) }
                if (target >= 0) gridState.animateScrollToItem(target)
            } finally {
                locate = false
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Crossfade(
            targetState = searching,
            animationSpec = tween(160),
            modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 8.dp),
            label = "搜索栏",
        ) { showSearch ->
            if (showSearch) {
                val focus = remember { FocusRequester() }
                LaunchedEffect(Unit) { focus.requestFocus() }
                OutlinedTextField(
                    value = query,
                    onValueChange = ::updateQuery,
                    singleLine = true,
                    placeholder = { Text("名称、地区、协议或地址", fontSize = 13.sp) },
                    leadingIcon = {
                        IconButton(onClick = ::closeSearch) {
                            Icon(AppIcons.ArrowBack, "退出搜索", Modifier.size(20.dp))
                        }
                    },
                    trailingIcon = {
                        if (query.isNotEmpty()) {
                            TextButton(onClick = { updateQuery("") }) { Text("清空") }
                        }
                    },
                    shape = RoundedCornerShape(CardRadius),
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                )
            } else {
                PageTopBar(title = "节点", badge = visible.size.toString()) {
                    if (data.nodes.isNotEmpty()) {
                        IconButton(onClick = { searching = true }) {
                            Icon(AppIcons.Search, "搜索节点", Modifier.size(21.dp))
                        }
                        val routeId = activeId ?: selectedId
                        IconButton(
                            enabled = data.nodes.any { it.id == routeId },
                            onClick = {
                                if (visible.none { it.id == routeId }) group = ALL_NODES
                                locate = true
                            },
                        ) {
                            Icon(AppIcons.Locate, "定位当前节点", Modifier.size(21.dp))
                        }
                    }
                    if (Runtime.testingAll && testJob?.isCompleted == false) {
                        IconButton(onClick = { testJob?.cancel() }) {
                            Icon(AppIcons.Stop, "停止测速", Modifier.size(20.dp))
                        }
                    } else {
                        IconButton(onClick = onOpenImport) {
                            Icon(AppIcons.Plus, "导入节点或订阅", Modifier.size(24.dp), tint = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }
        }
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val allowGrid = maxWidth >= 340.dp && LocalDensity.current.fontScale <= 1.15f
            val compact = (twoColumns ?: (maxWidth >= 600.dp)) && allowGrid
            val stacked = compact && maxWidth < 600.dp
            val short = maxHeight < 224.dp
            val iconsOnly = short && maxWidth < 540.dp * LocalDensity.current.fontScale
            Column(Modifier.fillMaxSize()) {
                if (data.nodes.isNotEmpty()) {
                    val canCancel = Runtime.testingAll && testJob?.isCompleted == false
                    val selectGroup: (String) -> Unit = {
                        group = it
                        gridState.requestScrollToItem(0)
                    }
                    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(top = 6.dp)) {
                        if (!short) GroupStrip(groups, validGroup, onSelect = selectGroup)
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            // Keep a usable list viewport even in landscape and with the IME open.
                            if (short) GroupStrip(groups, validGroup, Modifier.weight(1f), selectGroup)
                            NodeOptions(sort, hide, compact, allowGrid, iconsOnly) { twoColumns = !compact }
                            if (!short) Spacer(Modifier.weight(1f))
                            val label = when {
                                canCancel -> "取消 $tested/$testTotal"
                                Runtime.testingAll -> "检测中"
                                else -> "批量测速"
                            }
                            val action = if (canCancel) AppIcons.Stop else AppIcons.Speed
                            val enabled = canCancel || (!Runtime.testingAll && matches.isNotEmpty())
                            val onTest: () -> Unit = { if (canCancel) testJob?.cancel() else test(matches) }
                            if (iconsOnly) {
                                IconButton(onClick = onTest, enabled = enabled) {
                                    Icon(action, label, Modifier.size(19.dp))
                                }
                            } else {
                                TextButton(onClick = onTest, enabled = enabled) {
                                    Icon(action, null, Modifier.size(17.dp))
                                    Spacer(Modifier.width(5.dp))
                                    Text(label, fontSize = 13.sp)
                                }
                            }
                        }
                        val hidden = matches.size - visible.size
                        if (!short && hidden > 0 && visible.isNotEmpty()) {
                            Text(
                                "已隐藏 $hidden 个检测失败的节点，点击显示",
                                color = MaterialTheme.colorScheme.primary,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(CardRadius))
                                    .background(MaterialTheme.colorScheme.primaryContainer)
                                    .clickable { Runtime.setHideUnavailableNodes(false) }.padding(12.dp),
                            )
                        }
                    }
                }
                ScrollDivider(gridState.canScrollBackward)
                LazyVerticalGrid(
                    state = gridState,
                    columns = GridCells.Fixed(if (compact) 2 else 1),
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(SectionGap),
                    verticalArrangement = Arrangement.spacedBy(if (stacked) SectionGap else 8.dp),
                ) {
                    if (data.nodes.isEmpty()) {
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            EmptyStateCard(
                                icon = AppIcons.Nodes,
                                title = "还没有节点",
                                subtitle = "粘贴 HTTPS 订阅地址或节点链接，可一次导入多条。",
                                actionLabel = "导入节点或订阅",
                                onAction = onOpenImport,
                            )
                        }
                        return@LazyVerticalGrid
                    }
                    if (visible.isEmpty()) {
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            val hidden = matches.isNotEmpty()
                            val noFavorites = validGroup == FAVORITE_NODES && query.isBlank()
                            EmptyStateCard(
                                icon = if (noFavorites) StarOutline else AppIcons.Search,
                                title = when {
                                    hidden -> "已隐藏 ${matches.size} 个检测失败的节点"
                                    noFavorites -> "还没有收藏"
                                    else -> "没有匹配的节点"
                                },
                                subtitle = when {
                                    hidden -> "批量测速会重新检测这些节点。"
                                    noFavorites -> "点击节点旁的星标，将常用线路放在这里。"
                                    else -> "试试其他关键词，或切换到全部节点。"
                                },
                                actionLabel = if (hidden) "显示隐藏节点" else "查看全部节点",
                                onAction = {
                                    if (hidden) Runtime.setHideUnavailableNodes(false)
                                    else {
                                        group = ALL_NODES
                                        closeSearch()
                                    }
                                },
                            )
                        }
                    } else {
                        items(visible, key = { it.id }) { node ->
                            NodeCard(
                                node = node,
                                modifier = Modifier.animateItem(
                                    fadeInSpec = null, placementSpec = tween(180), fadeOutSpec = null,
                                ),
                                selected = node.id == selectedId,
                                active = node.id == activeId,
                                compact = stacked,
                                onSelect = {
                                    if (Runtime.connected && node.id != activeId) switchId = node.id
                                    else if (node.id != selectedId) Runtime.selectNode(node.id)
                                },
                                onTest = { test(listOf(node)) },
                                onDetails = { detailId = node.id },
                            )
                        }
                    }
                }
            }
        }
    }

    switchId?.let { id ->
        data.nodes.firstOrNull { it.id == id }?.let { node ->
            AlertDialog(
                onDismissRequest = { switchId = null },
                shape = RoundedCornerShape(CardRadius),
                title = { Text("切换节点？") },
                text = { Text("将断开当前连接并重新连接到「${node.name}」。", modifier = Modifier.verticalScroll(rememberScrollState())) },
                confirmButton = {
                    TextButton(
                        enabled = Runtime.connected && !Runtime.busy && !Runtime.modeBusy,
                        onClick = {
                            switchId = null
                            Runtime.selectNode(id)
                        },
                    ) { Text("切换并重连") }
                },
                dismissButton = { TextButton(onClick = { switchId = null }) { Text("取消") } },
            )
        }
    }
    detailId?.let { id ->
        data.nodes.firstOrNull { it.id == id }?.let { node ->
            NodeDetailDialog(
                node = node,
                subscriptionName = data.subscriptions.firstOrNull { it.id == node.subscriptionId }?.name,
                onDismiss = { detailId = null },
            )
        }
    }
}

@Composable
private fun GroupStrip(
    groups: List<Pair<String, String>>,
    selectedId: String,
    modifier: Modifier = Modifier,
    onSelect: (String) -> Unit,
) {
    val index = groups.indexOfFirst { it.first == selectedId }.coerceAtLeast(0)
    val state = rememberLazyListState(initialFirstVisibleItemIndex = index)
    LaunchedEffect(index) {
        val layout = state.layoutInfo
        val item = layout.visibleItemsInfo.firstOrNull { it.index == index }
        if (item == null || item.offset < 0 || item.offset + item.size > layout.viewportEndOffset) {
            state.animateScrollToItem(index)
        }
    }
    LazyRow(modifier = modifier, state = state, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(groups, key = { it.first }) { (id, label) ->
            val selected = selectedId == id
            val colors = MaterialTheme.colorScheme
            val background by animateColorAsState(
                if (selected) colors.primary else colors.surfaceVariant, tween(180), label = "分组背景",
            )
            val foreground by animateColorAsState(
                if (selected) colors.onPrimary else colors.onSurfaceVariant, tween(180), label = "分组文字",
            )
            Box(
                modifier = Modifier.widthIn(min = 54.dp, max = 204.dp).heightIn(min = 42.dp)
                    .clip(RoundedCornerShape(CardRadius)).background(background)
                    .selectable(selected, role = Role.Tab, onClick = { onSelect(id) }).padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label, fontSize = 13.sp, fontWeight = FontWeight.Medium,
                    color = foreground,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun NodeOptions(
    sort: Boolean,
    hide: Boolean,
    compact: Boolean,
    allowGrid: Boolean,
    iconsOnly: Boolean,
    onToggleColumns: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    Box {
        if (iconsOnly) {
            IconButton(onClick = { menu = true }) {
                Icon(AppIcons.FilterList, "筛选与排序", Modifier.size(20.dp))
            }
        } else {
            TextButton(onClick = { menu = true }) {
                Icon(AppIcons.FilterList, "筛选与排序", Modifier.size(18.dp))
                Spacer(Modifier.width(5.dp))
                Text(if (sort) "延迟优先" else "原始顺序", fontSize = 13.sp)
            }
        }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(
                text = { Text("按延迟排序") },
                trailingIcon = { if (sort) Icon(AppIcons.Check, "已启用", Modifier.size(18.dp)) },
                onClick = { Runtime.setSortNodesByLatency(!sort); menu = false },
            )
            DropdownMenuItem(
                text = { Text("隐藏检测失败的节点") },
                trailingIcon = { if (hide) Icon(AppIcons.Check, "已启用", Modifier.size(18.dp)) },
                onClick = { Runtime.setHideUnavailableNodes(!hide); menu = false },
            )
            if (allowGrid) {
                DropdownMenuItem(
                    text = { Text(if (compact) "切换为单列列表" else "切换为双列网格") },
                    onClick = { onToggleColumns(); menu = false },
                )
            }
        }
    }
}

@Composable
private fun NodeCard(
    node: Node,
    selected: Boolean,
    active: Boolean,
    compact: Boolean,
    onSelect: () -> Unit,
    onTest: () -> Unit,
    onDetails: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val background by animateColorAsState(
        if (selected) colors.primaryContainer else colors.surface, tween(200), label = "选中节点",
    )
    val border by animateColorAsState(
        if (selected) colors.primary else colors.outline, tween(200), label = "节点描边",
    )
    val shape = RoundedCornerShape(CardRadius)
    Card(
        modifier = modifier.fillMaxWidth().clip(shape)
            .selectable(selected, enabled = !Runtime.busy && !Runtime.modeBusy, role = Role.RadioButton, onClick = onSelect),
        shape = shape,
        colors = CardDefaults.cardColors(containerColor = background),
        border = BorderStroke(1.dp, border),
    ) {
        val summary: @Composable (Modifier) -> Unit = { modifier ->
            Column(modifier.padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    node.name,
                    fontSize = 14.sp,
                    lineHeight = 19.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    minLines = if (compact) 2 else 1,
                    maxLines = if (compact) 2 else 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val prefix = when {
                    active -> "已连接 · "
                    selected -> "已选 · "
                    else -> ""
                }
                val region = remember(node.name) { NodePresentation.regionCode(node.name) }
                Text(
                    "$prefix$region  ·  ${node.protocol}",
                    color = when {
                        active -> LocalSuperVpnColors.current.success
                        selected -> colors.primary
                        else -> colors.onSurfaceVariant
                    },
                    fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        val favorite: @Composable () -> Unit = {
            val scale by animateFloatAsState(if (node.favorite) 1.1f else 1f, tween(170), label = "收藏")
            val starColor by animateColorAsState(
                if (node.favorite) colors.primary else colors.onSurfaceVariant, tween(160), label = "收藏图标",
            )
            IconButton(onClick = { Runtime.toggleFavorite(node.id) }) {
                Icon(
                    if (node.favorite) StarFilled else StarOutline,
                    if (node.favorite) "取消收藏" else "收藏节点",
                    modifier = Modifier.size(20.dp).scale(scale),
                    tint = starColor,
                )
            }
        }
        val more: @Composable () -> Unit = {
            IconButton(onClick = onDetails) {
                Icon(AppIcons.MoreVert, "节点详情", Modifier.size(20.dp), tint = colors.onSurfaceVariant)
            }
        }
        if (compact) {
            summary(Modifier.fillMaxWidth().padding(horizontal = 10.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                favorite()
                LatencyButton(node.id, onTest, Modifier.weight(1f))
                more()
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 62.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                favorite()
                summary(Modifier.weight(1f).padding(end = 4.dp))
                LatencyButton(node.id, onTest, Modifier.widthIn(min = 52.dp))
                more()
            }
        }
    }
}

@Composable
private fun LatencyButton(id: String, onClick: () -> Unit, modifier: Modifier) {
    val result = Runtime.latencies[id]
    val ext = LocalSuperVpnColors.current
    val label = when {
        result == null -> "测速"
        result.status == "testing" -> "检测中"
        result.status == "ok" && result.delayMs != null -> "${result.delayMs} ms"
        else -> "失败"
    }
    val tint = when {
        result == null || result.status == "testing" -> MaterialTheme.colorScheme.primary
        NodePresentation.latencyTier(result.delayMs) == "good" -> ext.success
        NodePresentation.latencyTier(result.delayMs) == "medium" -> ext.warning
        else -> ext.danger
    }
    Box(
        modifier = modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(CardRadius))
            .clickable(enabled = !Runtime.testingAll, role = Role.Button, onClickLabel = "测试 TCP 延迟", onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = tint, fontSize = 12.sp, fontWeight = FontWeight.Medium)
    }
}

private val StarOutline by lazy { starIcon(false) }
private val StarFilled by lazy { starIcon(true) }

private fun starIcon(filled: Boolean) = ImageVector.Builder(
    name = "Favorite", defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f,
).apply {
    path(
        stroke = SolidColor(Color.Black), strokeLineWidth = 1.8f, strokeLineJoin = StrokeJoin.Round,
        fill = if (filled) SolidColor(Color.Black) else null,
    ) {
        moveTo(12f, 2.5f)
        lineTo(15f, 8.7f)
        lineTo(22f, 9.7f)
        lineTo(17f, 14.6f)
        lineTo(18.2f, 21.5f)
        lineTo(12f, 18.2f)
        lineTo(5.8f, 21.5f)
        lineTo(7f, 14.6f)
        lineTo(2f, 9.7f)
        lineTo(9f, 8.7f)
        close()
    }
}.build()

@Composable
private fun NodeDetailDialog(node: Node, subscriptionName: String?, onDismiss: () -> Unit) {
    val ext = LocalSuperVpnColors.current
    var name by remember(node.id) { mutableStateOf(node.name) }
    var copyLabel by remember { mutableStateOf("复制节点链接") }
    var confirmDelete by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val transport = node.outbound.optJSONObject("transport")?.optString("type") ?: "tcp"
    val tls = node.outbound.optJSONObject("tls")
    val security = when {
        tls?.optJSONObject("reality")?.optBoolean("enabled") == true -> "Reality"
        tls?.optBoolean("enabled") == true -> "TLS"
        else -> "无"
    }
    val active = node.id == Runtime.connectedNodeId && Runtime.connected
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            shape = RoundedCornerShape(CardRadius),
            title = { Text("删除节点？") },
            text = {
                val origin = if (node.subscriptionId != null) "更新订阅后可能重新出现。" else "删除后需要重新导入。"
                Text("将移除「${node.name}」。$origin", modifier = Modifier.verticalScroll(rememberScrollState()))
            },
            confirmButton = {
                TextButton(
                    enabled = !active && !Runtime.busy && !Runtime.testingAll,
                    onClick = { if (Runtime.removeNode(node.id)) onDismiss() },
                ) { Text("确认删除", color = ext.danger) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("取消") } },
        )
        return
    }
    FormDialog(
        title = "节点详情",
        onDismiss = onDismiss,
        actions = {
            TextButton(onClick = onDismiss) { Text("关闭") }
            Button(
                onClick = { if (name.trim() == node.name || Runtime.renameNode(node.id, name)) onDismiss() },
                enabled = name.isNotBlank(),
                shape = RoundedCornerShape(CardRadius),
            ) { Text("保存") }
        },
    ) {
        OutlinedTextField(
            value = name,
            onValueChange = { name = it.take(120) },
            label = { Text("节点名称") },
            singleLine = true,
            shape = RoundedCornerShape(CardRadius),
            modifier = Modifier.fillMaxWidth(),
        )
        DetailLine("协议", node.protocol)
        DetailLine("地址", "${node.host}:${node.port}")
        DetailLine("传输 / 安全", "$transport / $security")
        DetailLine("来源", subscriptionName ?: "手动导入")
        if (node.insecureRequested) {
            Text("该节点请求跳过证书校验，是否允许由网络设置决定。", fontSize = 12.sp, color = ext.warning)
        }
        if (active && !Runtime.busy && !Runtime.modeBusy && Runtime.effectiveMode != "direct") {
            ProxyDelayButton()
        }
        node.rawLink?.let { link ->
            OutlinedButton(
                onClick = {
                    val clip = ClipData.newPlainText("节点链接", link)
                    // Use the platform key directly for pre-33 devices.
                    clip.description.extras = PersistableBundle().apply {
                        putBoolean("android.content.extra.IS_SENSITIVE", true)
                    }
                    copyLabel = try {
                        val clipboard = checkNotNull(context.getSystemService(ClipboardManager::class.java))
                        clipboard.setPrimaryClip(clip)
                        "已复制节点链接"
                    } catch (_: Exception) {
                        "复制失败，请重试"
                    }
                },
                shape = RoundedCornerShape(CardRadius),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(AppIcons.Copy, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(copyLabel, fontSize = 13.sp)
            }
            Text("链接可能含有凭据，请只粘贴到可信应用。", color = ext.warning, fontSize = 12.sp)
        }
        if (active) {
            Text("正在使用此节点，断开后可删除。", style = MaterialTheme.typography.bodySmall)
        } else {
            TextButton(
                enabled = !Runtime.busy && !Runtime.testingAll,
                onClick = { confirmDelete = true },
            ) {
                Text("删除节点", color = ext.danger)
            }
        }
    }
}

/** An HTTP round trip through the active tunnel is a different metric from the TCP ranking. */
@Composable
private fun ProxyDelayButton() {
    val scope = rememberCoroutineScope()
    var result by remember(Runtime.connectedSince, Runtime.effectiveMode) { mutableStateOf<LatencyResult?>(null) }
    OutlinedButton(
        onClick = {
            scope.launch {
                result = LatencyResult("testing")
                result = SpeedTester.measureHttpDelay(useProxy = true)
            }
        },
        enabled = result?.status != "testing",
        shape = RoundedCornerShape(CardRadius),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            when (result?.status) {
                "testing" -> "检测中…"
                "ok" -> "代理往返 ${result?.delayMs} ms"
                "failed" -> "检测失败，点击重试"
                else -> "测试代理 HTTP 延迟"
            },
            fontSize = 13.sp,
        )
    }
}

@Composable
private fun DetailLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(label, modifier = Modifier.width(84.dp), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, modifier = Modifier.weight(1f), fontSize = 13.sp, fontWeight = FontWeight.Medium)
    }
}
