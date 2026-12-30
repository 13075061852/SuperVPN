package app.supervpn.android.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.supervpn.android.data.NodePresentation
import app.supervpn.android.data.Runtime
import app.supervpn.android.data.Subscription
import app.supervpn.android.data.SubscriptionFetcher
import app.supervpn.android.data.SubscriptionUsage
import app.supervpn.android.data.expirySortKey
import app.supervpn.android.data.refreshSubscriptions
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private enum class SourceOrder(val label: String) {
    Default("默认顺序"),
    Updated("最近更新"),
    Count("节点最多"),
    Expiry("即将到期"),
}

private enum class UpdateState { Idle, Running, Failed, Complete }

@Composable
fun SubscriptionsScreen(
    onOpenImport: () -> Unit,
    onSelectSubscription: (String) -> Unit = {},
    messages: SnackbarHostState? = null,
) {
    val scope = rememberCoroutineScope()
    val data = Runtime.data
    val currentId = Runtime.activeNode()?.subscriptionId
    var order by rememberSaveable { mutableStateOf(SourceOrder.Default) }
    var menu by remember { mutableStateOf(false) }
    var updateJob by remember { mutableStateOf<Job?>(null) }
    var batch by remember { mutableStateOf(emptySet<String>()) }
    var stopping by remember { mutableStateOf(false) }
    val busy = batch.isNotEmpty()
    val failures = remember { mutableStateMapOf<String, String>() }
    val completed = remember { mutableStateMapOf<String, Boolean>() }
    var renameTarget by remember { mutableStateOf<Subscription?>(null) }
    var deleteTarget by remember { mutableStateOf<Subscription?>(null) }
    var resetTrust by remember { mutableStateOf<Subscription?>(null) }
    LaunchedEffect(busy, completed.size) {
        if (!busy && completed.isNotEmpty()) {
            delay(1600L)
            completed.clear()
        }
    }

    val sorted = remember(data.subscriptions, order) {
        when (order) {
            SourceOrder.Default -> data.subscriptions
            SourceOrder.Updated -> data.subscriptions.sortedByDescending { it.updatedAt }
            SourceOrder.Count -> data.subscriptions.sortedByDescending { it.count }
            SourceOrder.Expiry -> data.subscriptions.sortedBy { it.usage?.expirySortKey() ?: Long.MAX_VALUE }
        }
    }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(data.subscriptions) {
        if (data.subscriptions.isEmpty()) return@LaunchedEffect
        while (true) {
            now = System.currentTimeMillis()
            delay(60_000L)
        }
    }

    fun update(sources: List<Subscription>) {
        if (batch.isNotEmpty() || sources.isEmpty()) return
        updateJob?.cancel()
        batch = sources.mapTo(mutableSetOf()) { it.id }
        completed.clear()
        stopping = false
        updateJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                refreshSubscriptions(
                    sources = sources,
                    fetch = { SubscriptionFetcher.fetchWithMetadata(it.url, it.tlsFingerprint) },
                    save = { original, plan ->
                        Runtime.data.subscriptions.any { it == original } && Runtime.saveImport(plan)
                    },
                ) { source, error ->
                    completed[source.id] = true
                    if (error == null) failures.remove(source.id) else failures[source.id] = error
                    Runtime.appendLog(error ?: "订阅已更新", if (error == null) "info" else "error")
                }
            } finally {
                batch = emptySet()
                stopping = false
            }
            val failed = sources.filter { it.id in failures }
            if (failed.isNotEmpty() && messages != null) {
                val message = if (failed.size == 1) failures.getValue(failed.single().id) else "部分订阅更新失败，原节点已保留"
                if (messages.showSnackbar(message, actionLabel = "重试") == SnackbarResult.ActionPerformed) {
                    update(failed.filter { it in Runtime.data.subscriptions })
                }
            }
        }
    }

    Column(Modifier.fillMaxSize().padding(horizontal = SectionGap)) {
        Spacer(Modifier.height(6.dp))
        PageTopBar(title = "订阅", badge = sorted.size.toString()) {
            if (sorted.isNotEmpty()) {
                if (busy) {
                    IconButton(
                        onClick = {
                            stopping = true
                            updateJob?.cancel()
                        },
                        enabled = !stopping,
                    ) {
                        Icon(AppIcons.Stop, "停止更新", Modifier.size(20.dp))
                    }
                } else {
                    IconButton(onClick = { update(sorted) }) {
                        Icon(AppIcons.Refresh, "全部更新", Modifier.size(20.dp))
                    }
                }
                Box {
                    IconButton(onClick = { menu = true }, enabled = !busy) {
                        Icon(AppIcons.FilterList, "订阅排序", Modifier.size(21.dp))
                    }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        SourceOrder.entries.forEach { choice ->
                            DropdownMenuItem(
                                text = { Text(choice.label) },
                                trailingIcon = {
                                    if (choice == order) Icon(AppIcons.Check, "已选", Modifier.size(18.dp))
                                },
                                onClick = { order = choice; menu = false },
                            )
                        }
                    }
                }
            }
            IconButton(enabled = !busy, onClick = onOpenImport) {
                Icon(AppIcons.Plus, "添加订阅或节点", Modifier.size(24.dp), tint = MaterialTheme.colorScheme.primary)
            }
        }
        val listState = rememberLazyListState()
        ScrollDivider(listState.canScrollBackward)
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = 6.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(SectionGap),
        ) {
            if (sorted.isEmpty()) {
                item {
                    EmptyStateCard(
                        icon = AppIcons.Subscriptions,
                        title = "还没有订阅",
                        subtitle = "导入 HTTPS 订阅后，可在这里更新节点，查看服务商提供的流量和到期时间。",
                        actionLabel = "添加订阅",
                        onAction = onOpenImport,
                    )
                }
            } else {
                items(sorted, key = { it.id }) { subscription ->
                    SubscriptionCard(
                        modifier = Modifier.animateItem(
                            fadeInSpec = tween(140), placementSpec = tween(210), fadeOutSpec = null,
                        ),
                        source = subscription,
                        now = now,
                        current = currentId == subscription.id,
                        busy = busy,
                        updating = subscription.id in batch && subscription.id !in completed,
                        stopping = stopping,
                        updated = subscription.id in completed,
                        error = failures[subscription.id],
                        onOpen = { onSelectSubscription(subscription.id) },
                        onUpdate = { update(listOf(subscription)) },
                        onRename = { renameTarget = subscription },
                        onResetTrust = { resetTrust = subscription },
                        onDelete = { deleteTarget = subscription },
                    )
                }
            }
        }
    }

    resetTrust?.let { target ->
        ToolConfirmation(
            "清除此订阅的证书信任？",
            "仅清除「${target.name}」已记住的证书，保留现有节点。下次更新将使用系统证书验证。",
            "清除信任", onDismiss = { resetTrust = null },
        ) {
            if (Runtime.forgetSubscriptionCertificate(target)) failures.remove(target.id)
            resetTrust = null
        }
    }

    renameTarget?.let { target ->
        var name by remember(target.id) { mutableStateOf(target.name) }
        FormDialog(
            title = "重命名订阅",
            onDismiss = { renameTarget = null },
            actions = {
                TextButton(onClick = { renameTarget = null }) { Text("取消") }
                Button(
                    onClick = { if (Runtime.renameSubscription(target.id, name)) renameTarget = null },
                    enabled = name.isNotBlank(),
                    shape = RoundedCornerShape(CardRadius),
                ) { Text("保存") }
            },
        ) {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it.take(80) },
                label = { Text("订阅名称") },
                singleLine = true,
                shape = RoundedCornerShape(CardRadius),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    deleteTarget?.let { target ->
        val count = data.nodes.count { it.subscriptionId == target.id }
        val inUse = target.id == currentId && Runtime.connected
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            shape = RoundedCornerShape(CardRadius),
            title = { Text(if (inUse) "订阅正在使用" else "删除订阅？") },
            text = {
                Text(
                    if (inUse) "请先断开连接，再删除此订阅。"
                    else "将从本机移除「${target.name}」及其中的 $count 个节点，手动导入的节点会保留。",
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                if (inUse) {
                    TextButton(onClick = { deleteTarget = null }) { Text("知道了") }
                } else {
                    TextButton(
                        enabled = !Runtime.busy && !busy,
                        onClick = {
                            if (Runtime.removeSubscription(target.id)) {
                                failures.remove(target.id)
                                deleteTarget = null
                            }
                        },
                    ) { Text("确认删除", color = MaterialTheme.colorScheme.error) }
                }
            },
            dismissButton = {
                if (!inUse) TextButton(onClick = { deleteTarget = null }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun SubscriptionCard(
    modifier: Modifier,
    source: Subscription,
    now: Long,
    current: Boolean,
    busy: Boolean,
    updating: Boolean,
    stopping: Boolean,
    updated: Boolean,
    error: String?,
    onOpen: () -> Unit,
    onUpdate: () -> Unit,
    onRename: () -> Unit,
    onResetTrust: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val ext = LocalSuperVpnColors.current
    val accent = if (ext.isDark) colors.primary else SubscriptionPurple
    val state = when {
        !current -> ""
        Runtime.connected -> "已连接 · "
        else -> "已选 · "
    }
    val timestamp = if (source.updatedAt <= 0L) "尚未更新"
        else "${NodePresentation.formatRelativeTime(source.updatedAt, now)}更新"
    val update = when {
        updating -> UpdateState.Running
        error != null -> UpdateState.Failed
        updated -> UpdateState.Complete
        else -> UpdateState.Idle
    }
    val status = when (update) {
        UpdateState.Running -> if (stopping) "停止中" else "正在更新"
        UpdateState.Failed -> "更新失败"
        UpdateState.Complete -> "已更新"
        UpdateState.Idle -> timestamp
    }
    var menu by remember { mutableStateOf(false) }
    OutlinedCardBox(
        modifier = modifier.clip(RoundedCornerShape(CardRadius))
            .semantics { stateDescription = state + status }
            .pressClickable(enabled = !busy, onClickLabel = "查看节点", pressedScale = 0.985f, onClick = onOpen),
        borderColor = if (current) accent.copy(alpha = 0.7f) else colors.outline,
        contentPadding = 0,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().animateContentSize(tween(180)),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = SectionGap, end = 4.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier.size(38.dp).background(if (current) accent else colors.primaryContainer, RoundedCornerShape(CardRadius)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(AppIcons.Subscriptions, null, Modifier.size(21.dp), tint = if (current) colors.onPrimary else accent)
                }
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        source.name, style = MaterialTheme.typography.titleMedium,
                        maxLines = 2, overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        "$state${source.count} 个节点   $status",
                        style = MaterialTheme.typography.bodySmall.copy(lineHeight = 17.sp, lineBreak = LineBreak.Heading),
                        color = when (update) {
                            UpdateState.Running -> accent
                            UpdateState.Failed -> ext.danger
                            UpdateState.Complete -> ext.success
                            UpdateState.Idle -> if (!current) colors.onSurfaceVariant else if (Runtime.connected) ext.success else accent
                        },
                    )
                }
                // All states use the menu's full touch target. A smaller spinner must not
                // collapse the header or move the quota and subsequent cards.
                Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    IconButton(onClick = { menu = true }, enabled = !busy) {
                        Crossfade(update, animationSpec = tween(140), label = "订阅更新状态") {
                            when (it) {
                                UpdateState.Running -> CircularProgressIndicator(
                                    Modifier.size(20.dp), strokeWidth = 2.dp, color = accent,
                                    trackColor = accent.copy(alpha = 0.15f),
                                )
                                UpdateState.Failed -> Icon(AppIcons.Info, "更新失败，打开订阅菜单", Modifier.size(20.dp), tint = ext.danger)
                                UpdateState.Complete -> Icon(AppIcons.Check, "订阅菜单", Modifier.size(20.dp), tint = ext.success)
                                UpdateState.Idle -> Icon(AppIcons.MoreVert, "订阅菜单", Modifier.size(20.dp), tint = colors.onSurfaceVariant)
                            }
                        }
                    }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        Text(
                            "$state$timestamp", fontSize = 12.sp, color = colors.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                        )
                        if (error != null) {
                            Text(error, fontSize = 12.sp, color = ext.danger, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
                        }
                        DropdownMenuItem(text = { Text("查看节点") }, onClick = { menu = false; onOpen() })
                        DropdownMenuItem(text = { Text(if (error == null) "更新" else "重试") }, onClick = { menu = false; onUpdate() })
                        HorizontalDivider(color = ext.divider)
                        DropdownMenuItem(text = { Text("重命名") }, onClick = { menu = false; onRename() })
                        if (source.tlsFingerprint != null) {
                            DropdownMenuItem(
                                text = { Text("清除证书信任") },
                                enabled = !busy,
                                onClick = { menu = false; onResetTrust() },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("删除订阅", color = ext.danger) },
                            enabled = !Runtime.busy,
                            onClick = { menu = false; onDelete() },
                        )
                    }
                }
            }
            HorizontalDivider(color = ext.divider, modifier = Modifier.padding(horizontal = SectionGap))
            Column(
                Modifier.fillMaxWidth().padding(SectionGap),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SubscriptionQuota(source.usage, now, accent)
            }
        }
    }
}

private fun quotaBytes(value: Long): String {
    val formatted = NodePresentation.formatBytes(value)
    return formatted.substringBefore(' ').removeSuffix(".00").removeSuffix(".0") + " " + formatted.substringAfter(' ')
}

@Composable
private fun QuotaLine(
    label: String,
    value: String,
    valueColor: Color = MaterialTheme.colorScheme.onSurface,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, fontSize = 13.sp, lineHeight = 19.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(10.dp))
        Text(
            value, modifier = Modifier.weight(1f), textAlign = TextAlign.End, fontWeight = FontWeight.Medium,
            fontSize = 13.sp, lineHeight = 19.sp, color = valueColor,
        )
    }
}

@Composable
private fun SubscriptionQuota(usage: SubscriptionUsage?, now: Long, accent: Color) {
    val colors = MaterialTheme.colorScheme
    val ext = LocalSuperVpnColors.current
    val muted = colors.onSurfaceVariant
    val used = usage?.used?.let(::quotaBytes)
    val quota = usage?.total?.takeIf { it > 0L }?.let(::quotaBytes)
    val balance = usage?.remaining
    val tint = when {
        balance == 0L -> ext.danger
        (usage?.percent ?: 0f) >= 90f -> ext.warning
        else -> accent
    }
    val remaining = balance?.let(::quotaBytes) ?: usage?.remainingText
    val remainingColor = when {
        remaining == null -> muted
        (usage?.percent ?: 0f) >= 90f -> tint
        else -> colors.onSurface
    }
    val expiry = usage?.expire
    val date = expiry?.let { NodePresentation.formatExpire(it) } ?: usage?.expiryText
    val (expiryLabel, expiryColor) = when {
        expiry == null -> "到期" to if (date == null) muted else colors.onSurface
        expiry <= now / 1000L -> "已到期" to ext.danger
        expiry <= now / 1000L + 7 * 86400L -> "即将到期" to ext.warning
        else -> "到期" to colors.onSurface
    }
    // Keep long provider-specific descriptions and large text readable at full width.
    if (LocalDensity.current.fontScale > 1.4f || (remaining?.length ?: 0) > 12 || (date?.length ?: 0) > 12) {
        QuotaLine("剩余流量", remaining ?: "暂未提供", remainingColor)
        QuotaLine(expiryLabel, date ?: "暂未提供", expiryColor)
    } else {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text("剩余流量", fontSize = 12.sp, color = muted)
                Text(
                    remaining ?: "暂未提供", fontSize = if (balance == null) 14.sp else 17.sp,
                    lineHeight = 22.sp, fontWeight = if (remaining == null) FontWeight.Medium else FontWeight.SemiBold,
                    color = remainingColor,
                )
            }
            Column(
                Modifier.weight(1f), horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(expiryLabel, fontSize = 12.sp, color = if (expiryColor == colors.onSurface) muted else expiryColor)
                Text(
                    date ?: "暂未提供", fontSize = 14.sp, lineHeight = 22.sp,
                    fontWeight = FontWeight.Medium, color = expiryColor, textAlign = TextAlign.End,
                )
            }
        }
    }
    if (usage != null && used != null && quota != null && balance != null) {
        val fraction by animateFloatAsState(usage.percent / 100f, tween(320), label = "流量用量")
        val pill = RoundedCornerShape(3.dp)
        Box(
            Modifier.fillMaxWidth().height(6.dp).progressSemantics(usage.percent / 100f)
                .background(tint.copy(alpha = if (ext.isDark) 0.20f else 0.13f), pill),
        ) {
            Box(Modifier.fillMaxWidth(fraction).height(6.dp).background(tint, pill))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("已用 $used", Modifier.weight(1f), fontSize = 12.sp, lineHeight = 18.sp, color = muted)
            Text("共 $quota", Modifier.weight(1f), textAlign = TextAlign.End, fontSize = 12.sp, lineHeight = 18.sp, color = muted)
        }
    } else {
        if (used != null) QuotaLine("已用流量", used) else {
            usage?.upload?.let { QuotaLine("上传", quotaBytes(it)) }
            usage?.download?.let { QuotaLine("下载", quotaBytes(it)) }
        }
        if (quota != null) QuotaLine("总流量", quota)
    }
    usage?.resetText?.let { QuotaLine("流量重置", it) }
    if (usage == null) return
    val cached = buildList {
        if (usage.cachedTraffic) add("流量")
        if (usage.cachedExpiry) add("到期时间")
        if (usage.cachedReset) add("重置时间")
    }
    if (cached.isNotEmpty()) {
        Text("${cached.joinToString("、")}为上次记录，本次未返回", fontSize = 12.sp, color = ext.warning)
    }
}
