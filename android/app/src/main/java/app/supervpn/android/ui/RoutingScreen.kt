package app.supervpn.android.ui

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.supervpn.android.data.Runtime
import app.supervpn.android.data.WebsiteRule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val ruleActions = listOf("direct" to "直连", "proxy" to "代理", "reject" to "拦截")
private val ruleFilters = listOf("all" to "全部") + ruleActions + ("disabled" to "停用")
private val appModes = listOf("all" to "全部应用", "bypass" to "绕过选中", "only" to "仅限选中")

@Composable
fun RoutingScreen(
    initialTab: String = "websites",
    onBack: (() -> Unit)? = null,
) {
    var tab by rememberSaveable(initialTab) { mutableStateOf(initialTab) }
    PageTransition(
        targetState = tab,
        forward = { _, to -> to == "apps" },
        label = "分流类别",
    ) { current ->
        if (current == "websites") {
            WebsiteRulesTab(onBack) { tab = "apps" }
        } else {
            PerAppRoutingTab(onBack) { tab = "websites" }
        }
    }
}

@Composable
private fun WebsiteRulesTab(onBack: (() -> Unit)?, openApps: () -> Unit) {
    val data = Runtime.data
    val listState = rememberLazyListState()
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf("all") }
    var showMenu by remember { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }
    var restoring by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<WebsiteRule?>(null) }
    var deleting by remember { mutableStateOf<WebsiteRule?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    val result = remember(data.websiteRules, query, filter) { searchRules(data.websiteRules, query, filter) }
    val enabledCount = remember(data.websiteRules) { data.websiteRules.count { it.enabled } }

    PinnedToolList(
        state = listState,
        title = {
            PageTopBar(title = "网站分流", onBack = onBack, actions = {
                IconButton(onClick = { adding = true }) {
                    Icon(AppIcons.Plus, "添加网站规则", tint = MaterialTheme.colorScheme.primary)
                }
                Box {
                    IconButton(onClick = { showMenu = true }) {
                        Icon(AppIcons.MoreVert, "更多分流操作")
                    }
                    DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                        DropdownMenuItem(text = { Text("恢复国内直连预设") }, onClick = {
                            showMenu = false
                            restoring = true
                        })
                        DropdownMenuItem(text = { Text("应用分流") }, onClick = {
                            showMenu = false
                            openApps()
                        })
                    }
                }
            })
        },
        controls = {
            ToolSearch(query, "搜索域名或输入网址预览规则") {
                query = it
                message = null
                listState.requestScrollToItem(0)
            }
        },
        filters = {
            ToolChoices(ruleFilters, filter) {
                filter = it
                message = null
                listState.requestScrollToItem(0)
            }
        },
        status = {
            val colors = MaterialTheme.colorScheme
            Column(Modifier.fillMaxWidth().animateContentSize(tween(160)), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    "显示 ${result.rows.size} 条 · 共启用 $enabledCount 条 · 点按编辑",
                    color = colors.onSurfaceVariant, fontSize = 12.sp,
                )
                if (result.domain != null) {
                    val action = result.match?.action ?: data.settings.defaultAction
                    val label = ruleActions.first { it.first == action }.second
                    val source = result.match?.domain?.let { if (it.length > 30) "…" + it.takeLast(29) else it } ?: "默认路由"
                    Row(
                        Modifier.fillMaxWidth().background(colors.primaryContainer, RoundedCornerShape(CardRadius))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(AppIcons.Routing, null, Modifier.size(18.dp), tint = colors.primary)
                        Text(
                            "规则模式预览 · $source → $label",
                            color = colors.onPrimaryContainer, fontSize = 13.sp, fontWeight = FontWeight.Medium,
                        )
                    }
                } else if (Runtime.effectiveMode != "rule") {
                    Text("网站分流仅在规则模式下生效", fontSize = 13.sp, color = LocalSuperVpnColors.current.warning)
                }
                message?.let {
                    Text(
                        it, fontSize = 13.sp, color = colors.primary,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        },
    ) {
        if (result.rows.isEmpty()) {
            item {
                EmptyStateCard(
                    AppIcons.Routing, "没有匹配的规则", "可修改搜索条件，或添加新的域名规则。",
                    actionLabel = "添加规则", onAction = { adding = true },
                )
            }
        } else {
            items(result.rows, key = { it.id }) { rule ->
                WebsiteRuleRow(
                    rule,
                    onEdit = { editing = rule },
                    onToggle = { Runtime.updateWebsiteRule(rule.id, enabled = it) },
                )
            }
        }
    }

    if (adding || editing != null) {
        val current = editing
        WebsiteRuleDialog(
            existing = current,
            initialDomain = result.domain.orEmpty(),
            onDismiss = { adding = false; editing = null },
            onDelete = { deleting = current; editing = null },
        ) { domain, action ->
            val error = if (current == null) Runtime.addWebsiteRule(domain, action)
            else if (Runtime.updateWebsiteRule(current.id, action = action)) null else "保存失败，请重试"
            if (error == null) {
                if (current == null) {
                    query = ""
                    filter = "all"
                    listState.requestScrollToItem(0)
                }
                message = if (current == null) "已添加规则" else "已更新 ${current.domain}"
                adding = false
                editing = null
            }
            error
        }
    }

    deleting?.let { rule ->
        ToolConfirmation(
            "删除规则？", "将移除 ${rule.domain} 及其子域名对应的这条规则。", "删除",
            destructive = true, onDismiss = { deleting = null },
        ) {
            message = if (Runtime.removeWebsiteRule(rule.id)) "已删除 ${rule.domain}" else "删除失败，请重试"
            deleting = null
        }
    }

    if (restoring) {
        ToolConfirmation(
            "恢复国内直连预设？", "只补充缺失的预设，保留现有规则和已停用的设置。", "恢复",
            onDismiss = { restoring = false },
        ) {
            val before = Runtime.data.websiteRules.size
            message = if (Runtime.restoreDomesticPresets()) {
                "已补充 ${Runtime.data.websiteRules.size - before} 条国内直连规则"
            } else "恢复失败，请重试"
            restoring = false
            listState.requestScrollToItem(0)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WebsiteRuleRow(rule: WebsiteRule, onEdit: () -> Unit, onToggle: (Boolean) -> Unit) {
    val ext = LocalSuperVpnColors.current
    val colors = MaterialTheme.colorScheme
    val (background, foreground) = when {
        !rule.enabled -> colors.surfaceVariant to colors.onSurfaceVariant
        rule.action == "proxy" -> colors.primaryContainer to colors.primary
        rule.action == "reject" -> ext.dangerContainer to ext.danger
        else -> ext.successContainer to ext.success
    }
    val badgeBackground by animateColorAsState(background, tween(160), label = "规则标签底色")
    val badgeText by animateColorAsState(foreground, tween(160), label = "规则标签文字")
    OutlinedCardBox(contentPadding = 0) {
        Row(
            Modifier.fillMaxWidth().padding(end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                Modifier.weight(1f).pressClickable(onClickLabel = "编辑规则", onClick = onEdit, pressedScale = 0.985f)
                    .heightIn(min = 54.dp).padding(start = 12.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FlowRow(
                    Modifier.weight(1f),
                    maxItemsInEachRow = if (LocalDensity.current.fontScale > 1.35f) 1 else 2,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Box(Modifier.align(Alignment.CenterVertically)) {
                        BadgePill(ruleActions.first { it.first == rule.action }.second, badgeBackground, badgeText)
                    }
                    Text(
                        rule.domain, modifier = Modifier.weight(1f).align(Alignment.CenterVertically),
                        fontSize = 14.sp, fontWeight = FontWeight.Medium,
                        maxLines = 2, overflow = TextOverflow.Ellipsis,
                        color = if (rule.enabled) colors.onSurface else colors.onSurfaceVariant,
                    )
                }
                Icon(AppIcons.Edit, null, modifier = Modifier.size(16.dp), tint = colors.onSurfaceVariant)
            }
            Switch(
                checked = rule.enabled,
                onCheckedChange = onToggle,
                colors = vpnSwitchColors(),
                modifier = Modifier.semantics { contentDescription = "启用 ${rule.domain} 规则" },
            )
        }
    }
}

@Composable
private fun WebsiteRuleDialog(
    existing: WebsiteRule?,
    initialDomain: String,
    onDismiss: () -> Unit,
    onDelete: () -> Unit,
    onSave: (String, String) -> String?,
) {
    var domain by remember { mutableStateOf(existing?.domain ?: initialDomain) }
    var action by remember { mutableStateOf(existing?.action ?: "direct") }
    var error by remember { mutableStateOf<String?>(null) }

    FormDialog(
        title = if (existing == null) "添加网站规则" else "编辑网站规则",
        onDismiss = onDismiss,
        error = error,
        actions = {
            TextButton(onClick = onDismiss) { Text("取消") }
            Button(
                onClick = { error = onSave(domain, action) },
                enabled = domain.isNotBlank() && action != existing?.action,
                shape = RoundedCornerShape(CardRadius),
            ) { Text(if (existing == null) "添加" else "保存") }
        },
    ) {
        if (existing == null) {
            OutlinedTextField(
                value = domain,
                onValueChange = { domain = it; error = null },
                label = { Text("域名或网址") },
                placeholder = { Text("example.com") },
                singleLine = true,
                shape = RoundedCornerShape(CardRadius),
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            Text(domain, fontWeight = FontWeight.SemiBold)
        }
        ToolChoices(ruleActions, action) { action = it }
        Text("匹配域名和子域名，优先采用更具体的域名规则。", color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (existing != null) {
            TextButton(onClick = onDelete) {
                Text("删除规则", color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Suppress("DEPRECATION")
private fun loadInstalledApps(pm: PackageManager, self: String): List<InstalledAppItem> {
    val map = linkedMapOf<String, ApplicationInfo>()
    val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    pm.queryIntentActivities(launcher, 0).forEach { resolve ->
        val info = resolve.activityInfo?.applicationInfo ?: return@forEach
        if (info.packageName != self && info.enabled) map[info.packageName] = info
    }
    runCatching { pm.getInstalledApplications(0) }.getOrDefault(emptyList()).forEach { info ->
        if (info.packageName != self && info.enabled) map[info.packageName] = info
    }
    return map.values.map { info ->
        InstalledAppItem(
            packageName = info.packageName,
            label = runCatching { pm.getApplicationLabel(info).toString() }.getOrDefault(info.packageName),
            isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0,
        )
    }.sortedWith(compareBy<InstalledAppItem> { it.isSystem }.thenBy { it.label.lowercase() })
}

@Composable
private fun PerAppRoutingTab(onBack: (() -> Unit)?, openWebsites: () -> Unit) {
    val context = LocalContext.current
    val settings = Runtime.data.settings
    // Allow browsing the picker before changing the saved routing policy.
    var choosingOnly by remember { mutableStateOf(false) }
    val mode = if (choosingOnly) "only" else settings.perAppMode
    var query by remember { mutableStateOf("") }
    var showSystem by remember { mutableStateOf(false) }
    var onlySelected by remember { mutableStateOf(false) }
    var clearing by remember { mutableStateOf(false) }
    var removingLast by remember { mutableStateOf<String?>(null) }
    var apps by remember { mutableStateOf<List<InstalledAppItem>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }

    LaunchedEffect(revision, mode != "all") {
        loading = true
        if (mode == "all") return@LaunchedEffect
        val result = withContext(Dispatchers.IO) {
            runCatching { loadInstalledApps(context.packageManager, context.packageName) }
        }
        failed = result.isFailure
        apps = result.getOrDefault(emptyList())
        loading = false
    }

    val selected = remember(settings.perAppPackages) { settings.perAppPackages.toSet() }
    val filtered = remember(apps, query, showSystem, onlySelected, selected) {
        filterApps(apps, selected, query, showSystem, onlySelected)
    }
    val available = remember(apps, selected) { apps.count { it.packageName in selected } }
    val lacksSelection = mode == "only" && !loading && !failed && available == 0
    LaunchedEffect(choosingOnly, loading, failed, available) {
        // Reuse an existing list when switching back from "all" or "bypass",
        // but only after the installed application list has been checked.
        if (choosingOnly && !loading && !failed && available > 0) {
            Runtime.setPerAppConfig("only", settings.perAppPackages)
            choosingOnly = false
        }
    }

    val listState = rememberLazyListState()
    PinnedToolList(
        state = listState,
        title = {
            PageTopBar(title = "应用分流", onBack = onBack, actions = {
                if (mode != "all") {
                    IconButton(onClick = { revision++ }, enabled = !loading) { Icon(AppIcons.Refresh, "刷新应用列表") }
                }
                IconButton(onClick = openWebsites) { Icon(AppIcons.Globe, "网站分流") }
            })
        },
        controls = {
            ToolChoices(appModes, mode) { next ->
                choosingOnly = next == "only"
                if (!choosingOnly) Runtime.setPerAppConfig(next, settings.perAppPackages)
                onlySelected = false
                listState.requestScrollToItem(0)
            }
            if (mode != "all") {
                Spacer(Modifier.height(8.dp))
                Text(
                    when {
                        choosingOnly -> "选择一个可用应用后自动保存。当前仍使用「${appModes.first { it.first == settings.perAppMode }.second}」。"
                        lacksSelection -> "没有可用的已选应用，请重新选择或切换到「全部应用」。"
                        mode == "bypass" -> "已选的 ${selected.size} 个应用绕过 VPN，其他应用交给 VPN。"
                        else -> "仅接管已选的 ${selected.size} 个应用，其他应用直接联网。"
                    },
                    fontSize = 13.sp, lineHeight = 19.sp,
                    color = if (lacksSelection && !choosingOnly) LocalSuperVpnColors.current.warning
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        filters = {
            if (mode != "all") ToolSearch(query, "搜索应用名称或包名") {
                query = it
                listState.requestScrollToItem(0)
            }
        },
        status = {
            if (mode != "all") {
                Row(
                    Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilterChip(
                        selected = onlySelected,
                        onClick = { onlySelected = !onlySelected; listState.requestScrollToItem(0) },
                        label = { Text("仅已选", fontSize = 12.sp) },
                        shape = RoundedCornerShape(CardRadius),
                    )
                    FilterChip(
                        selected = showSystem, enabled = !onlySelected,
                        onClick = { showSystem = !showSystem; listState.requestScrollToItem(0) },
                        label = { Text("含系统", fontSize = 12.sp) },
                        shape = RoundedCornerShape(CardRadius),
                    )
                    Spacer(Modifier.weight(1f))
                    IconButton(onClick = { clearing = true }, enabled = selected.isNotEmpty() && !loading) {
                        Icon(AppIcons.Trash, "清空已选应用", modifier = Modifier.size(19.dp))
                    }
                }
            }
        },
    ) {
        if (mode == "all") {
            item { AllAppsSummary(openWebsites) }
        } else {
            when {
                loading -> item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                failed -> item {
                    EmptyStateCard(
                        AppIcons.Apps, "无法读取应用列表", "请检查系统权限，或稍后再试。",
                        actionLabel = "重试", onAction = { revision++ },
                    )
                }
                filtered.isEmpty() -> item {
                    EmptyStateCard(
                        AppIcons.Apps, "没有符合条件的应用", "请调整筛选条件或刷新应用列表。",
                        actionLabel = "查看全部", onAction = { query = ""; onlySelected = false; showSystem = true },
                    )
                }
                else -> items(filtered, key = { it.packageName }) { app ->
                    val checked = app.packageName in selected
                    AppChoice(app, checked) { value ->
                        val next = if (value) selected + app.packageName else selected - app.packageName
                        if (mode == "only" && apps.none { it.packageName in next }) {
                            removingLast = app.packageName
                        } else if (Runtime.setPerAppConfig(mode, next.toList())) {
                            choosingOnly = false
                        }
                    }
                }
            }
        }
    }

    if (clearing) {
        val only = mode == "only"
        ToolConfirmation(
            if (only) "清空并切换到全部应用？" else "清空已选应用？",
            "将移除全部 ${selected.size} 项，包括未显示的应用。" +
                if (only) "切换后，除 SuperVPN 自身外的应用都将交给 VPN。" else "",
            if (only) "切换并清空" else "清空", destructive = true, onDismiss = { clearing = false },
        ) {
            if (Runtime.setPerAppConfig(if (only) "all" else mode, emptyList())) {
                onlySelected = false
                choosingOnly = false
            }
            clearing = false
        }
    }

    removingLast?.let { pkg ->
        ToolConfirmation(
            "需要保留一个可用应用",
            "请先勾选其他应用再移除这一项。也可以切换到「全部应用」，让 VPN 接管除 SuperVPN 自身外的所有应用。",
            "切换到全部应用", onDismiss = { removingLast = null },
        ) {
            if (Runtime.setPerAppConfig("all", (selected - pkg).toList())) {
                onlySelected = false
                choosingOnly = false
            }
            removingLast = null
        }
    }
}

@Composable
private fun AllAppsSummary(openWebsites: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    OutlinedCardBox(contentPadding = 0) {
        Row(
            Modifier.fillMaxWidth().padding(SectionGap),
            horizontalArrangement = Arrangement.spacedBy(SectionGap),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ToolIcon(AppIcons.Apps)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("接管范围", style = MaterialTheme.typography.titleMedium)
                Text(
                    "除 SuperVPN 自身外，所有应用都交给 VPN。实际流量去向由出站模式和规则决定。",
                    fontSize = 13.sp, lineHeight = 19.sp, color = colors.onSurfaceVariant,
                )
            }
        }
        HorizontalDivider(Modifier.padding(horizontal = SectionGap), color = LocalSuperVpnColors.current.divider)
        ToolMenuRow(
            icon = AppIcons.Globe, title = "网站分流",
            subtitle = websiteRoutingSummary(),
            showDivider = false, onClick = openWebsites,
        )
    }
}

@Composable
private fun AppChoice(app: InstalledAppItem, checked: Boolean, onChange: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val tint by animateColorAsState(
        if (checked) colors.primaryContainer else colors.surface, tween(160), label = "应用选中底色",
    )
    OutlinedCardBox(
        modifier = Modifier.pressFeedback(interaction, 0.985f).clip(RoundedCornerShape(CardRadius))
            .toggleable(
                value = checked, role = Role.Checkbox, onValueChange = onChange,
                interactionSource = interaction, indication = LocalIndication.current,
            ),
        borderColor = if (checked) colors.primary else colors.outline,
        containerColor = tint, contentPadding = 0,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Checkbox(checked = checked, onCheckedChange = null)
            Column(Modifier.weight(1f)) {
                Text(
                    app.label, fontSize = 14.sp, fontWeight = FontWeight.Medium,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                    color = if (app.available) colors.onSurface else LocalSuperVpnColors.current.warning,
                )
                Text(app.packageName, fontSize = 12.sp, color = colors.onSurfaceVariant)
            }
            if (app.isSystem) BadgePill("系统", colors.surfaceVariant, colors.onSurfaceVariant)
        }
    }
}
