package app.supervpn.android

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.ViewTreeObserver
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import app.supervpn.android.data.CrashGuard
import app.supervpn.android.data.Runtime
import app.supervpn.android.data.needsAppSelection
import app.supervpn.android.data.safeMessage
import app.supervpn.android.service.SuperVpnService
import app.supervpn.android.ui.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private var pendingStartAfterConsent = false

    private val consentLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val start = pendingStartAfterConsent
        pendingStartAfterConsent = false
        if (start && result.resultCode == Activity.RESULT_OK) continueAfterLoad(::startTunnel)
        else if (start) Runtime.lastError = "未获得 VPN 授权，请点击连接后允许系统请求"
    }

    private val notificationLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (pendingStartAfterConsent) {
            pendingStartAfterConsent = false
            continueAfterLoad(::prepareVpn)
        }
    }

    // A restored permission result can arrive before a new process finishes reading its profile.
    private fun continueAfterLoad(action: () -> Unit) {
        lifecycleScope.launch {
            if (Runtime.awaitStartup()) action()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("pendingStart", pendingStartAfterConsent)
        super.onSaveInstanceState(outState)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingStartAfterConsent = savedInstanceState?.getBoolean("pendingStart") == true
        try {
            val previousCrash = CrashGuard.read(this)
            if (Runtime.loading) avoidStartupFlash()
            setContent {
                SuperVpnTheme(themeMode = Runtime.data.settings.themeMode) {
                    Surface(modifier = Modifier.fillMaxSize()) {
                        if (Runtime.loading) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 3.dp)
                            }
                        } else SuperVpnApp(
                            initialCrashReport = previousCrash,
                            onConnect = { connect() },
                            onDisconnect = {
                                runCatching {
                                    startService(Intent(this, SuperVpnService::class.java).setAction(SuperVpnService.ACTION_STOP))
                                }.onFailure {
                                    stopService(Intent(this, SuperVpnService::class.java))
                                }
                            },
                        )
                    }
                }
            }
        } catch (t: Throwable) {
            CrashGuard.record(this, "MainActivity.onCreate", t)
            showFallbackCrashView(t)
        }
    }

    private fun avoidStartupFlash() {
        // Keep the launch window for short reads only. Longer reads show progress, never an empty library.
        val root = window.decorView
        val deadline = SystemClock.uptimeMillis() + 180L
        root.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                if (Runtime.loading && SystemClock.uptimeMillis() < deadline) return false
                root.viewTreeObserver.removeOnPreDrawListener(this)
                return true
            }
        })
    }

    private fun showFallbackCrashView(error: Throwable) {
        val scroll = ScrollView(this)
        val view = TextView(this).apply {
            setPadding(40, 64, 40, 64)
            textSize = 13f
            text = safeMessage("SuperVPN 启动遇到异常：\n\n${error.javaClass.name}: ${error.message}\n\n" +
                error.stackTraceToString()).take(4000)
        }
        scroll.addView(view)
        setContentView(scroll)
    }

    private fun connect() {
        if (pendingStartAfterConsent || Runtime.busy || Runtime.modeBusy) return
        if (Runtime.selectedNode() == null) {
            Runtime.lastError = "请先添加并选择节点"
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            val prefs = getSharedPreferences("permission_prompts", MODE_PRIVATE)
            if (!prefs.getBoolean("notifications", false)) {
                prefs.edit().putBoolean("notifications", true).apply()
                pendingStartAfterConsent = true
                runCatching { notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
                    .onSuccess { return }
                pendingStartAfterConsent = false
            }
        }
        prepareVpn()
    }

    private fun prepareVpn() {
        try {
            val prepared = VpnService.prepare(this)
            if (prepared != null) {
                pendingStartAfterConsent = true
                consentLauncher.launch(prepared)
            } else startTunnel()
        } catch (_: Exception) {
            pendingStartAfterConsent = false
            Runtime.lastError = "无法申请 VPN 权限，请检查系统设置"
        }
    }

    private fun startTunnel() {
        val node = Runtime.selectedNode() ?: return
        val settings = Runtime.data.settings
        if (settings.needsAppSelection { true }) {
            Runtime.needsAppSelection = true
            return
        }
        val intent = Intent(this, SuperVpnService::class.java)
            .setAction(SuperVpnService.ACTION_START)
            .putExtra(SuperVpnService.EXTRA_NODE_ID, node.id)
        runCatching { ContextCompat.startForegroundService(this, intent) }
            .onFailure { Runtime.lastError = "无法启动 VPN 服务，请检查系统权限后重试" }
    }
}

private enum class AppTab(val label: String) {
    Dashboard("首页"),
    Proxies("节点"),
    Profiles("订阅"),
    Tools("工具");

    fun iconVector(): ImageVector = when (this) {
        Dashboard -> AppIcons.Home
        Proxies -> AppIcons.Nodes
        Profiles -> AppIcons.Subscriptions
        Tools -> AppIcons.Tools
    }
}

@Composable
internal fun SuperVpnApp(
    initialCrashReport: String?,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val messages = remember { SnackbarHostState() }
    val screens = rememberSaveableStateHolder()
    var currentTab by rememberSaveable { mutableStateOf(AppTab.Dashboard) }
    var toolDestination by rememberSaveable { mutableStateOf(ToolDestination.Menu) }
    var toolFromHome by rememberSaveable { mutableStateOf(false) }
    var nodeSource by rememberSaveable { mutableStateOf<String?>(null) }
    var nodeKey by rememberSaveable { mutableIntStateOf(0) }
    var returnTo by rememberSaveable { mutableStateOf(AppTab.Dashboard) }
    var importAction by remember { mutableStateOf<ImportAction?>(null) }
    var crashReport by remember { mutableStateOf(initialCrashReport) }
    var checkingApps by remember { mutableStateOf(false) }

    fun requestConnection() {
        if (Runtime.connected || checkingApps || Runtime.busy || Runtime.modeBusy) return
        val settings = Runtime.data.settings
        if (settings.perAppMode != "only") {
            onConnect()
            return
        }
        val session = Runtime.session
        checkingApps = true
        scope.launch {
            try {
                val needsSelection = withContext(Dispatchers.IO) {
                    settings.needsAppSelection { pkg ->
                        @Suppress("DEPRECATION")
                        runCatching { context.packageManager.getApplicationInfo(pkg, 0).enabled }.getOrDefault(false)
                    }
                }
                if (session != Runtime.session || settings != Runtime.data.settings || Runtime.busy || Runtime.modeBusy) return@launch
                if (needsSelection) Runtime.needsAppSelection = true else onConnect()
            } finally {
                checkingApps = false
            }
        }
    }

    fun showNodes(source: String?) {
        returnTo = if (currentTab == AppTab.Profiles) AppTab.Profiles else AppTab.Dashboard
        screens.removeState(AppTab.Proxies.name)
        nodeKey++
        nodeSource = source
        currentTab = AppTab.Proxies
    }

    fun openToolFromHome(destination: ToolDestination) {
        // A saved subtab from the last visit must not override an explicit shortcut.
        screens.removeState(AppTab.Tools.name)
        toolDestination = destination
        toolFromHome = true
        currentTab = AppTab.Tools
    }

    fun select(tab: AppTab) {
        if (tab == AppTab.Tools) {
            toolFromHome = false
            toolDestination = ToolDestination.Menu
        }
        returnTo = AppTab.Dashboard
        currentTab = tab
    }

    val connectionError = Runtime.lastError
    LaunchedEffect(connectionError) {
        if (currentTab != AppTab.Dashboard && connectionError != null) {
            if (messages.showSnackbar(connectionError, actionLabel = "查看首页", duration = SnackbarDuration.Long) == SnackbarResult.ActionPerformed) {
                select(AppTab.Dashboard)
            }
        }
    }
    val saveError = Runtime.saveError
    LaunchedEffect(saveError) {
        if (saveError != null) {
            messages.showSnackbar(saveError)
            Runtime.saveError = null
        }
    }
    BackHandler(enabled = currentTab != AppTab.Dashboard) {
        select(if (currentTab == AppTab.Proxies) returnTo else AppTab.Dashboard)
    }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(messages) },
        bottomBar = {
            if (WindowInsets.ime.getBottom(LocalDensity.current) == 0) {
                BottomTabs(currentTab, ::select)
            }
        },
    ) { padding ->
        PageTransition(
            targetState = currentTab,
            forward = { from, to -> to.ordinal > from.ordinal },
            label = "主页面切换",
            modifier = Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding(),
        ) { tab ->
            screens.SaveableStateProvider(tab.name) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                    Box(Modifier.widthIn(max = 720.dp).fillMaxSize()) {
                        when (tab) {
                            AppTab.Dashboard -> DashboardScreen(
                                onConnect = ::requestConnection,
                                onDisconnect = onDisconnect,
                                onOpenNodes = { showNodes(null) },
                                onOpenImport = { importAction = ImportAction.Edit },
                                onQuickImport = { importAction = it },
                                onOpenTool = ::openToolFromHome,
                            )
                            AppTab.Proxies -> key(nodeKey) {
                                NodesScreen(
                                    initialGroupId = nodeSource,
                                    active = currentTab == AppTab.Proxies,
                                    onOpenImport = { importAction = ImportAction.Edit },
                                )
                            }
                            AppTab.Profiles -> SubscriptionsScreen(
                                onOpenImport = { importAction = ImportAction.Edit },
                                onSelectSubscription = { showNodes(it) },
                                messages = messages,
                            )
                            AppTab.Tools -> ToolsScreen(
                                destination = toolDestination,
                                active = currentTab == AppTab.Tools,
                                onNavigate = {
                                    if (it == ToolDestination.Menu && toolFromHome) select(AppTab.Dashboard)
                                    else toolDestination = it
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    if (Runtime.needsAppSelection && Runtime.data.settings.perAppMode == "only") {
        AlertDialog(
            onDismissRequest = { Runtime.needsAppSelection = false },
            shape = RoundedCornerShape(CardRadius),
            title = { Text("没有可接管的应用", style = MaterialTheme.typography.titleLarge) },
            text = {
                Text(
                    "应用分流设为「仅限选中」，但没有可用的已选应用。请重新选择，或切换到「全部应用」并连接。切换后，除 SuperVPN 自身外的应用都将按当前出站模式联网。",
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !Runtime.busy && !Runtime.modeBusy,
                    onClick = {
                        Runtime.needsAppSelection = false
                        if (Runtime.setPerAppConfig("all", Runtime.data.settings.perAppPackages)) requestConnection()
                    },
                ) { Text("使用全部应用并连接") }
            },
            dismissButton = {
                TextButton(onClick = {
                    Runtime.needsAppSelection = false
                    openToolFromHome(ToolDestination.AccessControl)
                }) { Text("选择应用") }
            },
        )
    }

    importAction?.let { action ->
        ImportSourceDialog(
            initialAction = action,
            onDismiss = { importAction = null },
            onImported = { group, summary ->
                importAction = null
                showNodes(group)
                scope.launch { messages.showSnackbar(summary) }
            },
        )
    }

    crashReport?.let { report ->
        AlertDialog(
            onDismissRequest = {
                CrashGuard.clear(context)
                crashReport = null
            },
            shape = RoundedCornerShape(CardRadius),
            title = { Text("上次运行检测到异常") },
            text = {
                Column(modifier = Modifier.fillMaxWidth().heightIn(max = 300.dp).verticalScroll(rememberScrollState())) {
                    Text(report, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    clipboard.setText(AnnotatedString(report))
                    CrashGuard.clear(context)
                    crashReport = null
                }) { Text("复制并关闭") }
            },
            dismissButton = {
                TextButton(onClick = {
                    CrashGuard.clear(context)
                    crashReport = null
                }) { Text("忽略") }
            },
        )
    }
}

@Composable
private fun BottomTabs(current: AppTab, select: (AppTab) -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surface) {
        Column(Modifier.windowInsetsPadding(WindowInsets.navigationBars)) {
            HorizontalDivider(color = LocalSuperVpnColors.current.divider, thickness = 0.8.dp)
            Row(
                Modifier.fillMaxWidth().selectableGroup().selectionTrack(
                    current.ordinal, AppTab.entries.size, MaterialTheme.colorScheme.primaryContainer,
                    CardRadius, tabIcons = true,
                ),
            ) {
                AppTab.entries.forEach { tab ->
                    val selected = tab == current
                    val tint by animateColorAsState(
                        if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        tween(180), label = "导航颜色",
                    )
                    val scale by animateFloatAsState(
                        if (selected) 1.04f else 0.94f, tween(200), label = "导航图标",
                    )
                    Column(
                        Modifier.weight(1f)
                            .pressSelectable(selected, role = Role.Tab, pressedScale = 0.93f) { select(tab) }
                            .padding(vertical = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Box(
                            Modifier.size(48.dp, 30.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(tab.iconVector(), null, Modifier.size(22.dp).graphicsLayer {
                                scaleX = scale
                                scaleY = scale
                            }, tint = tint)
                        }
                        Text(tab.label, color = tint, fontSize = 12.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
                    }
                }
            }
        }
    }
}
