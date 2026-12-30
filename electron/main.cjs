const { app, BrowserWindow, ipcMain, Tray, Menu, dialog, safeStorage, screen, shell, session: electronSession } = require('electron');
const path = require('node:path');
const fs = require('node:fs/promises');
const { createCoreSession, portAvailable } = require('./core-session.cjs');
const { pathToFileURL } = require('node:url');
const { randomBytes } = require('node:crypto');
const win = require('./windows.cjs');
const { fetchSubscription } = require('../desktop/subscription-fetch.cjs');
const { testLatency, getTestConcurrency } = require('./latency.cjs');
const { createNetworkQueue } = require('./network-info.cjs');
const { applyCoreMode, changeLiveMode } = require('./outbound-mode.cjs');
const { toggleTerminalProxy, terminalProxyView, reconcileTerminalProxy } = require('./terminal-proxy.cjs');
const { windowLayout } = require('./window-layout.cjs');
const { windowState, setAlwaysOnTop } = require('../desktop/window-controls.cjs');
const { scanPrograms } = require('../desktop/programs.cjs');
const { setProgramRule } = require('../desktop/program-rules.cjs');
const { runSpeedTest } = require('../desktop/speed-test.cjs');
const { createUpdateService } = require('../desktop/updates.cjs');
const { validateDownloadedInstaller } = require('../desktop/update-integrity.cjs');
const { createReconnectTracker, sameLine } = require('../desktop/reconnect-required.cjs');
const { createSubscriptionUsagePoller } = require('../desktop/subscription-usage-poller.cjs');
const networkQueue = createNetworkQueue(electronSession);
let updateService, usagePoller, startupReady, startupProxy, operationDone, disconnectRequested = false;
// A source build must not silently hand its window to an older installed EXE.
if (!app.isPackaged) {
  app.setName('SuperVPN Dev');
  const profile = path.join(app.getPath('appData'), 'SuperVPN Development');
  require('node:fs').mkdirSync(profile, { recursive: true });
  app.setPath('userData', profile);
}
let window, tray, state, api, quitting = false, installing = false, busy = false, admin = false;
let connection = { kind: null, stage: null, error: null }, logTimer;
let session = { connected: false, startedAt: null, upSpeed: 0, downSpeed: 0, connections: 0 }, logs = [];
let previousTotals = null, subscriptionApi, nodeManager, sourceEdits, connectionMode, websiteRules, importReport = null;
const reconnectTracker = createReconnectTracker({
  createConfig: state => api.createConfig(state),
  isBusy: () => busy,
  reconnect() {
    if (quitting || disconnectRequested || !sameLine(state, session) || state.settings.autoReconnect === false) return;
    void handle('automaticReconnect').catch(error => log(errorText(error), 'error'));
  }
});
let speedTest = { running: false }, speedAbort, speedPromise;
let testProgress = { running: false, total: 0, completed: 0, concurrency: 0 }, testAbort, testPromise, testUpdateTimer;
const controllerPort = 19090;
const dataPath = (name) => path.join(app.getPath('userData'), name);
const corePath = () => path.join(app.isPackaged ? process.resourcesPath : app.getAppPath() + '/resources', 'core', 'sing-box.exe');
const errorText = e => e.message || String(e);
function log(message, level = 'info') {
  logs.push({ time: new Date().toISOString(), level, message });
  if (logs.length > 200) logs.shift();
  if (!logTimer) logTimer = setTimeout(broadcast, 80);
}
// Node and subscription edits replace their arrays. Avoid rescanning all
// subscription/node pairs on every progress, traffic and log update.
let sources;
function publicSources() {
  const { nodes, subscriptions, settings: { honorImportedInsecure } } = state;
  if (sources?.nodes === nodes && sources.subscriptions === subscriptions && sources.honorImportedInsecure === honorImportedInsecure) return sources.public;
  const result = {
    subscriptions: (state.subscriptions || []).map(({ url, ...sub }) => ({
      ...sub, allowInsecure: sub.certificatePolicy !== 'strict' && (sub.allowInsecure === true || state.settings.honorImportedInsecure !== false),
      legacyNodeIds: nodeManager.legacyCandidateIds(state, { url })
    })),
    nodes: nodes.map(({ outbound, ...n }) => ({ ...n, tlsInsecureAllowed: api.tlsCompatibilityAllowed(state, n) }))
  };
  sources = { nodes, subscriptions, honorImportedInsecure, public: result };
  return result;
}
function view() {
  const { terminalProxyBackup, ...publicState } = state;
  return {
    ...publicState, ...publicSources(), windowState: windowState(window),
    terminalProxy: terminalProxyView(terminalProxyBackup, state.settings.mixedPort),
    importReport, testProgress, speedTest,
    updateInfo: updateService?.view() || { supported: false, phase: 'development', currentVersion: app.getVersion() },
    session, reconnectRequired: reconnectTracker.needsRestart,
    connection: { ...connection, pending: reconnectTracker.pending, canReconnect: sameLine(state, session),
      portPending: session.connected && core.active?.port !== state.settings.mixedPort },
    logs, busy,
    environment: { desktop: true, autoReconnect: true, programDiscovery: true, speedTesting: true, websiteRouting: true,
      websiteOpening: true, connectedEditing: true, connectedNodeEditing: true, connectedNodeDeletion: true,
      admin, coreReady: !!global.coreReady, version: app.getVersion(), packaged: app.isPackaged, development: !app.isPackaged }
  };
}
function broadcast() {
  clearTimeout(logTimer); logTimer = null;
  if (window && !window.isDestroyed()) window.webContents.send('update', view());
}
function broadcastTests() {
  if (testUpdateTimer) return;
  testUpdateTimer = setTimeout(() => { testUpdateTimer = null; broadcast(); }, 16);
}
async function save() {
  if (!safeStorage.isEncryptionAvailable()) throw new Error('Windows 凭据加密不可用，无法安全保存节点');
  const file = dataPath('state.bin');
  await fs.writeFile(file + '.tmp', safeStorage.encryptString(JSON.stringify(state)));
  await fs.rename(file + '.tmp', file);
}
const core = createCoreSession({
  win, dataPath, corePath, controllerPort, log,
  onStage(stage) { connection.stage = stage; broadcast(); },
  onStopped() {
    reconnectTracker.stopped();
    if (!connection.kind) connection.error = '代理内核意外退出，当前未连接';
    previousTotals = null;
    session = { connected: false, startedAt: null, upSpeed: 0, downSpeed: 0, connections: 0 };
    networkQueue.cancel();
    broadcast();
  },
  onReady(config, activeNode) {
    reconnectTracker.started(config);
    session = { connected: true, node: { id: activeNode.id, name: activeNode.name, host: activeNode.host, port: activeNode.port, protocol: activeNode.protocol, subscriptionId: activeNode.subscriptionId || null }, nodeId: activeNode.id, subscriptionId: activeNode.subscriptionId || null, startedAt: Date.now(), upSpeed: 0, downSpeed: 0, connections: 0 };
    log('本地代理服务已启动。远端可用性取决于节点，请用实际网络请求验证');
  }
});
async function stop() {
  reconnectTracker.cancel();
  connection = { kind: 'disconnect', stage: 'restore', error: null };
  networkQueue.cancel();
  broadcast();
  try { await core.stop(); }
  finally { connection.kind = connection.stage = null; }
}
async function start() {
  if (session.connected) return;
  if (state.mode !== 'system') { state = connectionMode.systemProxyState(state); await save(); }
  await runConnection('connect');
}
async function runConnection(kind) {
  if (quitting || disconnectRequested) throw new Error('已取消连接');
  if (!global.coreReady) throw new Error('未找到 sing-box 内核。请先运行 npm run core:download，再重新启动客户端');
  const replacing = kind !== 'connect';
  if (replacing && !session.connected) throw new Error('当前连接已结束');
  reconnectTracker.cancel();
  connection = { kind, stage: 'check', error: null };
  networkQueue.cancel();
  const startTime = performance.now();
  try {
    const config = api.createConfig(state, { controllerSecret: randomBytes(32).toString('hex'), controllerPort });
    const activeNode = state.nodes.find(n => n.id === state.selectedNodeId);
    const snapshot = startupProxy;
    startupProxy = null;
    await core.start({ config, settings: state.settings, activeNode, replacing, startupProxy: snapshot });
    log(`${replacing ? '重连' : '连接'}完成，用时 ${Math.round(performance.now() - startTime)} ms`);
  } catch (error) {
    if (kind === 'automatic' && !quitting && !disconnectRequested) {
      connection.error = session.connected ? '自动重连失败，仍在使用原配置' : '自动重连失败，当前未连接';
    }
    throw error;
  } finally { connection.kind = connection.stage = null; }
}
async function fetchSubscriptionUsage(subscription) {
  const fetched = await fetchSubscription(subscription.url);
  const parsed = subscriptionApi.parseSubscription(fetched.body);
  return { usage: fetched.usage, information: parsed.information || [] };
}
function beginOperation() {
  let finish;
  operationDone = new Promise(resolve => { finish = resolve; });
  busy = true;
  return () => {
    busy = false;
    operationDone = null;
    finish();
    broadcast();
  };
}
async function applyAutomaticUsage(subscription, result) {
  if (quitting || busy || !(state.subscriptions || []).some(sub => sub === subscription)) return false;
  // Missing provider metadata is not evidence of zero usage or an empty plan.
  if (!result.usage && !result.information.length) return false;
  const nextUsage = result.usage || subscription.usage;
  const currentInfo = (state.informationNodes || []).filter(node => node.subscriptionId === subscription.id);
  const nextSubInfo = result.information.length
    ? result.information.map(node => ({ ...node, subscriptionId: subscription.id }))
    : currentInfo;
  const usageChanged = JSON.stringify(subscription.usage || null) !== JSON.stringify(nextUsage || null);
  const infoChanged = result.information.length > 0 && JSON.stringify(currentInfo.map(n => n.name)) !== JSON.stringify(nextSubInfo.map(n => n.name));
  const nextSubscriptions = state.subscriptions.map(sub => sub === subscription ? { ...sub, usage: nextUsage, usageUpdatedAt: Date.now() } : sub);
  if (!usageChanged && !infoChanged) {
    state = { ...state, subscriptions: nextSubscriptions };
    broadcast();
    return false;
  }
  const finish = beginOperation();
  const previous = state;
  state = { ...state,
    subscriptions: nextSubscriptions,
    informationNodes: infoChanged
      ? [...(state.informationNodes || []).filter(node => node.subscriptionId !== subscription.id), ...nextSubInfo]
      : (state.informationNodes || [])
  };
  try { await save(); return true; }
  catch { state = previous; return false; }
  finally { finish(); }
}
async function importSubscription(url, existingId, displayName) {
  if (existingId && !(state.subscriptions || []).some(s => s.id === existingId)) throw new Error('订阅不存在');
  const downloaded = await readSubscription(url);
  const staged = stageSubscription(state, url, existingId, displayName, downloaded);
  await commitImport(staged.state, staged.report);
  log(staged.message);
}
async function readSubscription(url) {
  const fetched = await fetchSubscription(url);
  return { parsed: subscriptionApi.parseSubscription(fetched.body), usage: fetched.usage };
}
function stageSubscription(base, url, existingId, displayName, { parsed, usage }) {
  // Only persistence updates the saved state. The scheduler checks line identity before a restart.
  const existing = (base.subscriptions || []).find(s => s.id === existingId);
  if (existingId && !existing) throw new Error('订阅不存在');
  const id = existingId || randomBytes(8).toString('hex');
  const previousSource = existing?.url === url ? existing : null;
  const sub = { id, url, certificatePolicy: previousSource?.certificatePolicy, name: displayName || existing?.name || new URL(url).hostname, updatedAt: Date.now(), count: parsed.nodes.length, skipped: parsed.skipped, usage, usageUpdatedAt: Date.now(), allowInsecure: previousSource?.allowInsecure === true };
  const legacy = nodeManager.legacyCandidateIds(base, sub);
  const next = nodeManager.replaceSubscription(base, parsed, sub);
  // An old HTTPS-proxy placeholder may itself be the active manual node.
  if (!session.connected && legacy.includes(next.selectedNodeId)) next.selectedNodeId = next.nodes.find(n => n.subscriptionId === id)?.id || null;
  return {
    state: next,
    report: { subscriptionId: id, imported: parsed.nodes.length, total: parsed.total, skipped: parsed.skipped, information: parsed.information?.length || 0, failures: parsed.failures, secureOverrides: parsed.secureOverrides },
    message: `订阅共 ${parsed.total} 个节点：${parsed.nodes.length} 个可选，${parsed.skipped} 个不兼容；证书策略：${sub.certificatePolicy !== 'strict' && (sub.allowInsecure || base.settings.honorImportedInsecure !== false) ? '按节点显式参数连接' : '严格校验'}`
  };
}
async function commitImport(next, report) {
  const previous = state;
  state = next;
  try { await save(); } catch (e) { state = previous; throw e; }
  importReport = report;
}
async function importLinks(payload) {
  const entries = subscriptionApi.prepareImportLinks(payload, state.subscriptions);
  const prepared = entries.map(entry => {
    if (entry.kind === 'subscription') return { ...entry, existingId: (state.subscriptions || []).find(sub => sub.url === entry.url)?.id };
    try { return { ...entry, node: api.parseLink(entry.link) }; }
    catch { throw new Error(`第 ${entry.lineNumber} 行：节点链接不受支持或参数无效`); }
  });
  for (const entry of prepared) {
    if (entry.kind !== 'subscription') continue;
    try { entry.downloaded = await readSubscription(entry.url); }
    catch (error) { throw new Error(`第 ${entry.lineNumber} 行：${errorText(error)}`); }
  }

  let next = state, manualCount = 0;
  const report = { imported: 0, total: 0, skipped: 0, information: 0, failures: {}, secureOverrides: 0, subscriptionIds: [] };
  const messages = [];
  for (const entry of prepared) {
    if (entry.kind === 'node') {
      const { node } = entry;
      next = { ...next, nodes: [...next.nodes, node], selectedNodeId: next.selectedNodeId || node.id };
      manualCount++;
      report.imported++;
      report.total++;
      if (node.insecureRequested) report.secureOverrides++;
      continue;
    }
    const staged = stageSubscription(next, entry.url, entry.existingId, entry.name, entry.downloaded);
    next = staged.state;
    report.subscriptionIds.push(staged.report.subscriptionId);
    for (const key of ['imported', 'total', 'skipped', 'information', 'secureOverrides']) report[key] += staged.report[key];
    for (const [reason, count] of Object.entries(staged.report.failures)) report.failures[reason] = (report.failures[reason] || 0) + count;
    messages.push(staged.message);
  }
  if (report.subscriptionIds.length) report.subscriptionId = report.subscriptionIds[0];
  await commitImport(next, report);
  if (manualCount) log(`已导入 ${manualCount} 个独立节点`);
  for (const message of messages) log(message);
}
async function handle(method, payload) {
  if (method === 'checkForUpdates') {
    if (!updateService?.view().supported) throw new Error('自动更新仅在安装版可用');
    void updateService.check(true);
    return view();
  }
  if (method === 'get') return view();
  if (method === 'programs') return scanPrograms(payload?.refresh === true);
  if (method === 'cancelSpeedTest') {
    speedAbort?.abort();
    if (speedPromise) await speedPromise;
    return view();
  }
  if (method === 'alwaysOnTop') {
    try { setAlwaysOnTop(window, payload); } finally { broadcast(); }
    return view();
  }
  if (method === 'openWebsite') {
    const url = websiteRules.websiteRuleUrl(state, payload);
    try { await shell.openExternal(url); } catch { throw new Error('无法打开默认浏览器，请检查系统浏览器设置'); }
    return view();
  }
  if (method === 'networkInfo') {
    if (connection.kind) throw new Error('正在切换连接');
    return networkQueue.request({ connected: session.connected, mode: state.mode, port: core.active?.port ?? state.settings.mixedPort,
      startedAt: session.startedAt, outboundMode: state.settings.outboundMode });
  }
  if (method === 'minimize' || method === 'close') {
    if (method === 'minimize') window.minimize(); else window.close();
    return;
  }
  if (quitting) throw new Error('客户端正在退出');
  if (method === 'disconnect' && busy && operationDone) {
    disconnectRequested = true;
    reconnectTracker.cancel();
    core.cancel();
    await operationDone;
    disconnectRequested = false;
    if (quitting) return view();
  }
  if (busy) throw new Error('正在处理上一项操作，请稍候');
  const previousState = state;
  const finish = beginOperation();
  try {
    broadcast();
    if (method === 'installUpdate') {
      if (payload?.confirmed === true && updateService?.view().phase === 'ready') window?.hide();
      try { await updateService.install(payload?.confirmed === true); }
      catch (error) { window?.show(); throw error; }
    } else if (method === 'terminalProxy') {
      if (payload === true && state.mode !== 'system') throw new Error('终端代理需要系统代理模式的本地端口，请先切换接管模式');
      if (payload === true && session.connected && core.active?.port !== state.settings.mixedPort) throw new Error('请先重连，使新的本地端口生效');
      await toggleTerminalProxy({ enabled: payload, port: state.settings.mixedPort, backup: state.terminalProxyBackup,
        read: win.readUserProxyEnvironment, write: win.writeUserProxyEnvironment,
        persist: async backup => {
          const previous = state.terminalProxyBackup;
          if (backup) state.terminalProxyBackup = backup; else delete state.terminalProxyBackup;
          try { await save(); } catch (error) { if (previous) state.terminalProxyBackup = previous; else delete state.terminalProxyBackup; throw error; }
        }
      });
    }
    else if (method === 'connect') await start();
    else if (method === 'disconnect') { await stop(); log('已断开连接，系统代理已恢复'); }
    else if (method === 'reconnect' || method === 'automaticReconnect') {
      if (!sameLine(state, session)) throw new Error('当前线路已变更，请手动选择');
      if (method === 'reconnect' || (reconnectTracker.needsRestart && state.settings.autoReconnect !== false)) {
        await runConnection(method === 'reconnect' ? 'reconnect' : 'automatic');
      }
    } else if (method === 'dismissConnectionError') connection.error = null;
    else if (method === 'import') {
      await importLinks(payload);
    } else if (method === 'editNode') {
      const edited = sourceEdits.editNode(state, payload, { testing: testProgress.running });
      const reconnect = edited.connectionChanged && session.connected && session.nodeId === payload.id;
      const previous = state;
      state = edited.state;
      if (reconnect) state.selectedNodeId = payload.id;
      try { await save(); } catch (e) { state = previous; throw e; }
      if (reconnect && session.connected && state.settings.autoReconnect !== false) {
        reconnectTracker.saved(state, session, { schedule: false });
        try { await runConnection('automatic'); }
        catch { throw new Error('节点参数已保存，但自动重连失败。请检查节点参数后重新连接'); }
      }
    } else if (method === 'editSubscription') {
      const sub = (state.subscriptions || []).find(s => s.id === payload?.id);
      if (!sub) throw new Error('订阅不存在');
      const name = sourceEdits.editName(payload.name);
      if (payload.url !== undefined && (typeof payload.url !== 'string' || payload.url.length > 16384)) throw new Error('订阅地址无效或过长');
      const url = payload.url?.trim();
      if (url && url !== sub.url) {
        if (testProgress.running) throw new Error('请先停止测速再替换订阅地址');
        await importSubscription(url, sub.id, name);
      } else {
        const previous = state;
        state = sourceEdits.renameSubscription(state, sub.id, name);
        try { await save(); } catch (e) { state = previous; throw e; }
      }
    } else if (method === 'refreshSubscriptionUsage') {
      const sub = (state.subscriptions || []).find(s => s.id === payload);
      if (!sub) throw new Error('订阅不存在');
      const fetched = await fetchSubscription(sub.url);
      const parsed = subscriptionApi.parseSubscription(fetched.body);
      const previous = state;
      state = { ...state, subscriptions: state.subscriptions.map(s => s.id === sub.id ? { ...s, usage: fetched.usage || s.usage, usageUpdatedAt: Date.now() } : s),
        informationNodes: parsed.information.length
          ? [...(state.informationNodes || []).filter(n => n.subscriptionId !== sub.id), ...parsed.information.map(n => ({ ...n, subscriptionId: sub.id }))]
          : (state.informationNodes || []) };
      try { await save(); } catch (e) { state = previous; throw e; }
    } else if (method === 'refreshSubscription') {
      const sub = (state.subscriptions || []).find(s => s.id === payload);
      if (!sub) throw new Error('订阅不存在');
      await importSubscription(sub.url, sub.id);
    } else if (method === 'deleteSubscription') {
      if (!(state.subscriptions || []).some(s => s.id === payload)) throw new Error('订阅不存在');
      const previous = state;
      state = nodeManager.removeSubscription(state, payload);
      try { await save(); } catch (e) { state = previous; throw e; }
    } else if (method === 'removeLegacyNodes') {
      if (session.connected) throw new Error('请先断开连接再清理旧条目');
      const sub = (state.subscriptions || []).find(s => s.id === payload);
      if (!sub) throw new Error('订阅不存在');
      const ids = nodeManager.legacyCandidateIds(state, sub);
      state.nodes = state.nodes.filter(n => !ids.includes(n.id));
      if (ids.includes(state.selectedNodeId)) state.selectedNodeId = state.nodes.find(n => n.subscriptionId === sub.id)?.id || state.nodes[0]?.id || null;
      await save();
    } else if (method === 'subscriptionSecurity') {
      if (session.connected) throw new Error('请先断开当前代理，再修改证书策略');
      if (testProgress.running) { testAbort?.abort(); await testPromise; }
      const previous = state;
      state = nodeManager.setSubscriptionSecurity(state, payload);
      try { await save(); } catch (e) { state = previous; throw e; }
      log(payload.allowInsecure ? '用户已确认：仅按本订阅显式要求跳过代理证书验证；测试网站证书仍严格校验' : '此订阅已恢复严格代理证书校验', payload.allowInsecure ? 'warn' : 'info');
    } else if (method === 'speedTest') {
      if (speedTest.running || testProgress.running) throw new Error('已有测试正在运行，请先停止');
      if (payload?.confirmed !== true) throw new Error('请先确认带宽测试会消耗订阅流量');
      if (!global.coreReady) throw new Error('代理内核未就绪');
      const node = state.nodes.find(n => n.id === state.selectedNodeId && n.id === payload?.nodeId);
      if (!node) throw new Error('当前节点已改变，请重新开始测试');
      const snapshot = { ...node, outbound: api.effectiveOutbound(state, node) };
      const config = api.createConfig({ ...state, mode: 'system' });
      speedAbort = new AbortController();
      speedTest = { running: true, nodeId: node.id, nodeName: node.name, startedAt: Date.now(), phase: 'starting' };
      speedPromise = runSpeedTest({ node: snapshot, config, core: corePath(), runtimeFile: dataPath(`runtime-${process.pid}-speed.json`), signal: speedAbort.signal,
        onUpdate: patch => { speedTest = { ...speedTest, ...patch }; broadcast(); }
      }).catch(() => { speedTest = { ...speedTest, phase: 'error', error: '测速未能完成，请检查节点或稍后重试' }; }).finally(() => {
        speedTest = { ...speedTest, running: false, live: null, finishedAt: Date.now(), ...(speedAbort.signal.aborted ? { phase: 'cancelled' } : {}) }; broadcast();
      });
    } else if (method === 'testNodes') {
      if (speedTest.running) throw new Error('请先停止当前节点速度测试');
      if (testProgress.running) throw new Error('正在测试节点');
      if (!global.coreReady) throw new Error('请先安装 sing-box 内核');
      const ids = Array.isArray(payload) ? payload : [];
      if (ids.length > 2000) throw new Error('一次最多测试 2000 个节点');
      const nodes = state.nodes.filter(n => ids.includes(n.id)).map(n => ({ ...n, outbound: api.effectiveOutbound(state, n) }));
      if (!nodes.length) throw new Error('没有可测试的节点');
      const config = api.createConfig({ ...state, mode: 'system', selectedNodeId: nodes[0].id });
      testAbort = new AbortController();
      testProgress = { running: true, total: nodes.length, completed: 0, concurrency: getTestConcurrency(nodes.length) };
      state.nodeChecks ||= {};
      testPromise = testLatency({ nodes, config, core: corePath(), runtimeFile: dataPath(`runtime-${process.pid}-check.json`), signal: testAbort.signal,
        onStart: id => { if (state.nodes.some(n => n.id === id)) state.nodeChecks[id] = { status: 'testing' }; broadcastTests(); },
        onResult: (id, result) => { if (state.nodes.some(n => n.id === id)) state.nodeChecks[id] = result; testProgress.completed++; broadcastTests(); }
      }).catch(() => log('节点测试未能完成，请检查内核与网络', 'error')).finally(() => {
        state.nodeChecks = Object.fromEntries(Object.entries(state.nodeChecks || {}).filter(([, v]) => v.status !== 'testing'));
        clearTimeout(testUpdateTimer); testUpdateTimer = null;
        testProgress.running = false; broadcast();
      });
    } else if (method === 'cancelTests') {
      testAbort?.abort();
    } else if (method === 'dismissReport') {
      importReport = null;
    } else if (method === 'deleteNode') {
      const previous = state;
      state = nodeManager.removeManualNode(state, payload);
      // The running core and session keep the configuration loaded at connection time.
      if (state !== previous) {
        try { await save(); } catch (error) { state = previous; throw error; }
      }
    } else if (method === 'selectNode') {
      if (!state.nodes.some(n => n.id === payload)) throw new Error('节点不存在');
      if (state.selectedNodeId !== payload || (session.connected && session.nodeId && session.nodeId !== payload)) {
        const previous = state;
        state = { ...state, selectedNodeId: payload };
        try { await save(); } catch (error) { state = previous; throw error; }
        if (session.connected) {
          reconnectTracker.saved(state, session, { schedule: false });
          await runConnection('switch');
        }
      }
    } else if (method === 'mode') {
      if (session.connected) throw new Error('请先断开连接再切换模式');
      state.mode = connectionMode.validateSystemMode(payload); await save();
    } else if (method === 'settings') {
      if (session.connected && payload?.outboundMode !== undefined) {
        if (Object.keys(payload).length !== 1 || !['rule', 'global', 'direct'].includes(payload.outboundMode)) throw new Error('请单独切换出站模式');
        const previous = state.settings.outboundMode || 'rule', active = core.active;
        await changeLiveMode({ previous, next: payload.outboundMode,
          apply: mode => {
            if (!active || core.active !== active) throw new Error('当前连接已结束');
            return applyCoreMode(mode, { port: controllerPort, secret: active.secret });
          },
          persist: async mode => {
            const previousSettings = state.settings;
            state.settings = { ...state.settings, outboundMode: mode };
            try { await save(); } catch (error) { state.settings = previousSettings; throw error; }
          }
        });
        return { ...view(), busy: false };
      }
      const next = { ...state.settings };
      for (const key of ['autoReconnect', 'bypassLan', 'autoStart', 'silentStart', 'closeToTray']) if (typeof payload?.[key] === 'boolean') next[key] = payload[key];
      if (payload?.mixedPort !== undefined) {
        if (state.terminalProxyBackup && payload.mixedPort !== state.settings.mixedPort) throw new Error('请先恢复终端代理，再修改本地端口');
        if (!Number.isInteger(payload.mixedPort) || payload.mixedPort < 1024 || payload.mixedPort > 65535 || payload.mixedPort === controllerPort) throw new Error('端口须为 1024–65535，且不能为 19090');
        if (session.connected && payload.mixedPort !== core.active?.port) await portAvailable(payload.mixedPort);
        next.mixedPort = payload.mixedPort;
      }
      if (['proxy', 'direct'].includes(payload?.defaultAction)) next.defaultAction = payload.defaultAction;
      if (['rule', 'global', 'direct'].includes(payload?.outboundMode)) next.outboundMode = payload.outboundMode;
      const changeLogin = next.autoStart !== state.settings.autoStart;
      if (changeLogin && next.autoStart && !app.isPackaged) throw new Error('开机自启需在安装后的客户端中设置');
      const previous = state;
      state = { ...state, settings: next };
      try {
        if (changeLogin) app.setLoginItemSettings({ openAtLogin: next.autoStart, args: ['--autostart'] });
        await save();
      } catch (error) {
        state = previous;
        if (changeLogin) app.setLoginItemSettings({ openAtLogin: previous.settings.autoStart, args: ['--autostart'] });
        throw error;
      }
    } else if (method === 'setWebsiteRule' || method === 'deleteWebsiteRule') {
      const previous = state;
      state = method === 'setWebsiteRule' ? websiteRules.setWebsiteRule(state, payload) : websiteRules.removeWebsiteRule(state, payload);
      try { await save(); } catch (error) { state = previous; throw error; }
    } else if (method === 'setProgramRule') {
      const previous = state;
      state = setProgramRule(state, payload);
      try { await save(); } catch (e) { state = previous; throw e; }
    } else if (method === 'addRule') {
      if (!/^[^\\/:*?"<>|\r\n]+\.exe$/i.test(payload?.process || '')) throw new Error('请输入有效的程序名，例如 chrome.exe');
      if (!['proxy', 'direct', 'reject'].includes(payload.action)) throw new Error('无效动作');
      const previous = state;
      state = { ...state, rules: [...state.rules, { id: randomBytes(8).toString('hex'), process: payload.process, action: payload.action, enabled: true }] };
      try { await save(); } catch (error) { state = previous; throw error; }
    } else if (method === 'toggleRule' || method === 'deleteRule') {
      const previous = state;
      state = { ...state, rules: method === 'toggleRule' ? state.rules.map(r => r.id === payload ? { ...r, enabled: !r.enabled } : r) : state.rules.filter(r => r.id !== payload) };
      try { await save(); } catch (error) { state = previous; throw error; }
    } else if (method === 'pickProcess') {
      const result = await dialog.showOpenDialog(window, { title: '选择要分流的程序', filters: [{ name: 'Windows 程序', extensions: ['exe'] }], properties: ['openFile'] });
      return result.canceled ? null : path.basename(result.filePaths[0]);
    } else if (method === 'clearLogs') logs = [];
    else throw new Error('不支持的操作');
    if (previousState !== state && session.connected && !quitting && !disconnectRequested) {
      const enabledNow = previousState.settings.autoReconnect === false && state.settings.autoReconnect === true;
      if (reconnectTracker.saved(state, session, { enabledNow })) connection.error = null;
    }
    return { ...view(), busy: false };
  } finally { finish(); }
}
function createWindow() {
  const display = screen.getDisplayNearestPoint(screen.getCursorScreenPoint());
  window = new BrowserWindow({ ...windowLayout(display.workArea), title: 'SuperVPN', icon: path.join(__dirname, 'app.ico'), backgroundColor: '#f7f6fc', frame: false, show: false, webPreferences: { preload: path.join(__dirname, 'preload.cjs'), contextIsolation: true, nodeIntegration: false, sandbox: true } });
  window.webContents.setWindowOpenHandler(() => ({ action: 'deny' }));
  window.webContents.on('will-navigate', e => e.preventDefault());
  if (app.isPackaged) window.loadFile(path.join(__dirname, '../dist/index.html'));
  else window.loadURL('http://127.0.0.1:5188');
  window.once('ready-to-show', () => { if (!(process.argv.includes('--autostart') && state.settings.silentStart)) window.show(); });
  window.on('close', e => { if (!quitting && state.settings.closeToTray) { e.preventDefault(); window.hide(); } else if (!quitting) { e.preventDefault(); app.quit(); } });
  tray = new Tray(path.join(__dirname, 'tray.ico'));
  tray.setToolTip('SuperVPN');
  tray.setContextMenu(Menu.buildFromTemplate([{ label: '打开 SuperVPN', click: () => { window.show(); window.focus(); } }, { label: '断开连接', click: () => startupReady.then(() => handle('disconnect')).catch(e => log(errorText(e), 'error')) }, { type: 'separator' }, { label: '退出', click: () => app.quit() }]));
  tray.on('double-click', () => window.show());
}
if (!app.requestSingleInstanceLock()) app.quit();
else {
  app.on('second-instance', () => { if (window) { window.show(); window.restore(); window.focus(); } });
  app.whenReady().then(async () => {
    if (process.platform !== 'win32') throw new Error('当前版本仅支持 Windows');
    const startupInfo = win.readStartupInfo();
    const coreAvailable = fs.access(corePath()).then(() => true, () => false);
    api = await import(pathToFileURL(path.join(__dirname, '../shared/proxy.js')).href);
    subscriptionApi = await import(pathToFileURL(path.join(__dirname, '../shared/subscription.js')).href);
    nodeManager = await import(pathToFileURL(path.join(__dirname, '../shared/node-manager.js')).href);
    sourceEdits = await import(pathToFileURL(path.join(__dirname, '../shared/source-edits.js')).href);
    websiteRules = await import(pathToFileURL(path.join(__dirname, '../shared/website-rules.js')).href);
    state = api.defaultState();
    try { state = { ...state, ...JSON.parse(safeStorage.decryptString(await fs.readFile(dataPath('state.bin')))) }; }
    catch (e) { if (e.code !== 'ENOENT') throw new Error('本地配置无法解密或读取。为避免丢失节点，客户端未覆盖原文件'); }
    state = nodeManager.normalizeNodeState(state);
    const { seedDomesticWebsiteRules } = await import(pathToFileURL(path.join(__dirname, '../shared/default-website-rules.js')).href);
    const seeded = seedDomesticWebsiteRules(state);
    if (seeded !== state) { state = seeded; await save(); }
    connectionMode = await import(pathToFileURL(path.join(__dirname, '../shared/connection-mode.js')).href);
    if (state.mode !== 'system') { state = connectionMode.systemProxyState(state); await save(); }
    // Desktop UI removed defaultAction in favor of outboundMode; reset any legacy
    // saved 'direct' fallback so Rule mode reliably routes unmatched traffic via proxy.
    if (state.settings?.defaultAction !== 'proxy') {
      state = { ...state, settings: { ...state.settings, defaultAction: 'proxy' } };
      await save();
    }
    if (state.settings.honorImportedInsecure === undefined) {
      state.settings = { ...state.settings, honorImportedInsecure: true };
      const changed = new Set(state.nodes.filter(n => n.insecureRequested && !state.subscriptions.some(s => s.id === n.subscriptionId && (s.allowInsecure || s.certificatePolicy === 'strict'))).map(n => n.id));
      state.nodeChecks = Object.fromEntries(Object.entries(state.nodeChecks || {}).filter(([id]) => !changed.has(id)));
      await save();
    }
    // Legacy successful delays included cold handshakes; do not present them
    // as the new unified metric after upgrading. Keep current/failure results.
    state.nodeChecks = Object.fromEntries(Object.entries(state.nodeChecks || {}).filter(([, check]) => check.status !== 'ok' || ['warm', 'cold'].includes(check.measurement)));
    startupReady = (async () => {
      const stale = (await fs.readdir(app.getPath('userData'))).filter(name => /^runtime-\d+(?:-core-\d+|-check(?:-[0-3])?|-speed)?\.json$/.test(name));
      const [info, available, recovered] = await Promise.all([
        startupInfo, coreAvailable, core.recoverProxy(),
        ...stale.map(name => fs.rm(dataPath(name), { force: true }))
      ]);
      global.coreReady = available;
      admin = !!info?.admin;
      // The first connection can share the startup registry read. setProxy
      // compares the live values before writing. Never reuse a pre-recovery snapshot.
      if (info?.proxy && recovered === undefined) {
        startupProxy = info.proxy;
        setTimeout(() => { startupProxy = null; }, 5000).unref();
      }
      if (info?.environment) {
        const synced = reconcileTerminalProxy(state.terminalProxyBackup, info.environment, state.settings.mixedPort);
        if (synced.changed) {
          if (synced.backup) state.terminalProxyBackup = synced.backup; else delete state.terminalProxyBackup;
          await save();
        }
      }
    })();
    ipcMain.handle('client', async (event, method, payload) => {
      if (event.sender !== window?.webContents || event.senderFrame !== window.webContents.mainFrame) throw new Error('非法请求来源');
      await startupReady;
      return handle(method, payload);
    });
    // Paint the startup view while Windows checks and recovery finish. No
    // renderer operation (including autoconnect) may race those checks.
    createWindow();
    await startupReady;
    if (quitting) return;
    const nativeUpdater = app.isPackaged ? require('electron-updater').autoUpdater : null;
    updateService = createUpdateService({ updater: nativeUpdater, enabled: app.isPackaged, currentVersion: app.getVersion(),
      onUpdate: info => { if (tray && !tray.isDestroyed()) tray.setToolTip(info.phase === 'ready' ? 'SuperVPN · 更新已下载' : 'SuperVPN'); broadcast(); },
      validateInstaller: validateDownloadedInstaller,
      prepareInstall: async () => {
        testAbort?.abort(); speedAbort?.abort();
        await Promise.all([testPromise, speedPromise]);
        await stop(); await save();
      },
      beginInstall: () => {
        installing = quitting = true;
        window?.hide();
        nativeUpdater.quitAndInstall(false, true);
      }
    });
    updateService.start();
    usagePoller = createSubscriptionUsagePoller({
      list: () => state.subscriptions || [], fetchUsage: fetchSubscriptionUsage, applyUsage: applyAutomaticUsage,
      isBusy: () => busy || quitting
    });
    usagePoller.start();
    // Backend changes take effect only after a manual exit and launch.
    // Never restart a client that may be carrying the development network.
    log(global.coreReady ? '客户端就绪，等待连接' : '尚未安装内核，请运行 npm run core:download', global.coreReady ? 'info' : 'warn');
    let polling = false;
    setInterval(async () => {
      if (!session.connected || polling) return;
      const active = core.active;
      if (!active) return;
      polling = true;
      try {
        const stats = await core.stats();
        if (active !== core.active || !session.connected) return;
        const now = Date.now(), elapsed = previousTotals ? (now - previousTotals.time) / 1000 : 1;
        session = { ...session, connections: stats.connections?.length || 0, upSpeed: previousTotals ? Math.max(0, (stats.uploadTotal - previousTotals.up) / elapsed) : 0, downSpeed: previousTotals ? Math.max(0, (stats.downloadTotal - previousTotals.down) / elapsed) : 0 };
        previousTotals = { time: now, up: stats.uploadTotal || 0, down: stats.downloadTotal || 0 }; broadcast();
      } catch {
        if (active === core.active && session.connected) {
          previousTotals = null;
          session = { ...session, connections: 0, upSpeed: 0, downSpeed: 0 };
          broadcast();
        }
      }
      finally { polling = false; }
    }, 1500).unref();
  }).catch(e => { dialog.showErrorBox('SuperVPN 启动失败', errorText(e)); app.exit(1); });
  app.on('before-quit', e => {
    usagePoller?.dispose();
    if (installing) return;
    e.preventDefault();
    if (quitting) return;
    quitting = true;
    testAbort?.abort(); speedAbort?.abort();
    reconnectTracker.cancel();
    networkQueue.cancel();
    core.cancel();
    Promise.all([startupReady, operationDone, testPromise, speedPromise]).then(stop).then(() => { updateService?.dispose(); tray?.destroy(); app.exit(0); }).catch(err => { dialog.showErrorBox('系统代理恢复失败', '请在 Windows 设置中关闭手动代理。恢复记录已保留，下次启动会重试。\n' + errorText(err)); app.exit(1); });
  });
}
