// Only this build-time bundle can enter the private rules context. There is no
// filesystem, network, DOM or module loader in the embedded runtime.
import { defaultState, createConfig, parseLink, effectiveOutbound } from '../shared/proxy.js';
import { parseSubscription, prepareImportLinks } from '../shared/subscription.js';
import { parseSubscriptionUsage } from '../shared/subscription-usage.js';
import * as nodes from '../shared/node-manager.js';
import { editNode, editName, renameSubscription } from '../shared/source-edits.js';
import { seedDomesticWebsiteRules } from '../shared/default-website-rules.js';
import { setWebsiteRule, removeWebsiteRule, websiteRuleUrl } from '../shared/website-rules.js';
import { setProgramRule } from '../desktop/program-rules.cjs';
import { reconcileTerminalProxy } from '../electron/terminal-proxy.cjs';

globalThis.crypto = { randomUUID: nativeUuid };
globalThis.structuredClone = value => JSON.parse(JSON.stringify(value));
globalThis.URLSearchParams = class {
  constructor(entries = []) { this.entries = entries; }
  get(key) { return this.entries.find(e => e[0] === key)?.[1] ?? null; }
  has(key) { return this.get(key) !== null; }
  set(key, value) {
    this.entries = this.entries.filter(entry => entry[0] !== key);
    this.entries.push([key, String(value)]);
  }
  toString() { return this.entries.map(pair => pair.map(encodeURIComponent).join('=')).join('&'); }
};
globalThis.URL = class {
  constructor(raw) {
    const url = JSON.parse(nativeUrl(raw));
    if (!url) throw new Error('链接无效');
    Object.assign(this, url);
    this.searchParams = new URLSearchParams(url.query);
  }
};

// Shared code uses Web TextDecoder at both Base64 boundaries. These bindings
// decode strings in Rust to avoid constructing a multi-megabyte JS byte array.
function initial(raw, environment) {
  const defaults = defaultState();
  const settings = { ...defaults.settings, autoReconnect: true, ...raw.settings, defaultAction: 'proxy' };
  let s = nodes.normalizeNodeState({ ...defaults, ...raw, mode: 'system', settings });
  s = seedDomesticWebsiteRules(s);
  const changed = new Set(raw.settings?.honorImportedInsecure === undefined
    ? s.nodes.filter(n => n.insecureRequested && !s.subscriptions.some(sub => sub.id === n.subscriptionId && (sub.allowInsecure || sub.certificatePolicy === 'strict'))).map(n => n.id)
    : []);
  s.nodeChecks = Object.fromEntries(Object.entries(s.nodeChecks ?? {}).filter(([id, check]) =>
    !changed.has(id) && check.status !== 'testing' && (check.status !== 'ok' || ['warm','cold'].includes(check.measurement))));
  if (environment) {
    const { backup } = reconcileTerminalProxy(s.terminalProxyBackup, environment, s.settings.mixedPort);
    if (backup) s.terminalProxyBackup = backup;
    else delete s.terminalProxyBackup;
  }
  return s;
}

function subscription(s, id) {
  const found = s.subscriptions.find(sub => sub.id === id);
  if (!found) throw new Error('订阅不存在');
  return found;
}

function prepare(s, method, p, testing) {
  if (method === 'import') {
    return prepareImportLinks(p, s.subscriptions).map(entry => {
      if (entry.kind === 'subscription') return { ...entry, id: s.subscriptions.find(item => item.url === entry.url)?.id };
      try { return { kind: 'node', node: parseLink(entry.link) }; }
      catch { throw new Error('第 ' + entry.lineNumber + ' 行：节点链接不受支持或参数无效'); }
    });
  }
  const edit = method === 'editSubscription';
  const sub = subscription(s, edit ? p?.id : p);
  const name = edit ? editName(p.name) : sub.name;
  if (edit && p.url !== undefined && (typeof p.url !== 'string' || p.url.length > 16384)) throw new Error('订阅地址无效或过长');
  const url = edit && p.url?.trim() || sub.url;
  if (edit && url === sub.url) return [{ kind: 'rename', id: sub.id, name }];
  if (edit && testing) throw new Error('请先停止测速再替换订阅地址');
  return [{ kind: 'subscription', id: sub.id, name, url }];
}

function applyImport(s, entries, connected) {
  const report = { imported: 0, total: 0, skipped: 0, information: 0, failures: {}, secureOverrides: 0, subscriptionIds: [] };
  for (const entry of entries) {
    if (entry.kind === 'rename') return { state: renameSubscription(s, entry.id, entry.name) };
    if (entry.kind === 'node') {
      const { node } = entry;
      s = { ...s, nodes: [...s.nodes, node], selectedNodeId: s.selectedNodeId || node.id };
      report.imported++; report.total++;
      if (node.insecureRequested) report.secureOverrides++;
      continue;
    }
    const { url, parsed, usage } = entry;
    const existing = entry.id ? subscription(s, entry.id) : null;
    const source = existing?.url === url ? existing : null;
    const id = entry.id || nativeUuid();
    const sub = { id, url, certificatePolicy: source?.certificatePolicy, allowInsecure: source?.allowInsecure === true,
      name: entry.name || existing?.name || new URL(url).hostname, updatedAt: Date.now(), usage, usageUpdatedAt: Date.now() };
    const previous = nodes.legacyCandidateIds(s, sub);
    s = nodes.replaceSubscription(s, parsed, sub);
    if (!connected && previous.includes(s.selectedNodeId)) s.selectedNodeId = s.nodes.find(n => n.subscriptionId === id)?.id || null;
    report.subscriptionIds.push(id);
    report.subscriptionId = id;
    report.total += parsed.total; report.imported += parsed.nodes.length;
    report.information += parsed.information.length;
    report.skipped += parsed.skipped; report.secureOverrides += parsed.secureOverrides;
    for (const [reason, count] of Object.entries(parsed.failures)) report.failures[reason] = (report.failures[reason] || 0) + count;
  }
  return { state: s, report };
}

function edit(s, { method, p, testing, session }) {
  const connected = !!session.connected;
  switch (method) {
    case 'editNode': {
      const edited = editNode(s, p, { testing });
      if (connected && session.nodeId === p.id && edited.connectionChanged) {
        edited.state.selectedNodeId = p.id;
        return { state: edited.state, activeEdit: true };
      }
      return { state: edited.state };
    }
    case 'selectNode':
      if (!s.nodes.some(n => n.id === p)) throw new Error('节点不存在');
      return { state: { ...s, selectedNodeId: p } };
    case 'deleteNode': return { state: nodes.removeManualNode(s, p) };
    case 'deleteSubscription': subscription(s, p); return { state: nodes.removeSubscription(s, p) };
    case 'removeLegacyNodes': {
      if (connected) throw new Error('请先断开连接再清理旧条目');
      const ids = nodes.legacyCandidateIds(s, subscription(s, p));
      s.nodes = s.nodes.filter(n => !ids.includes(n.id));
      if (ids.includes(s.selectedNodeId)) s.selectedNodeId = s.nodes.find(n => n.subscriptionId === p)?.id || s.nodes[0]?.id || null;
      return { state: s };
    }
    case 'subscriptionSecurity':
      if (connected) throw new Error('请先断开当前代理，再修改证书策略');
      return { state: nodes.setSubscriptionSecurity(s, p) };
    case 'setWebsiteRule': return { state: setWebsiteRule(s, p) };
    case 'deleteWebsiteRule': return { state: removeWebsiteRule(s, p) };
    case 'setProgramRule': return { state: setProgramRule(s, p) };
    case 'addRule':
      if (!['proxy', 'direct', 'reject'].includes(p?.action)) throw new Error('无效动作');
      setProgramRule(s, p); // same executable validation for the legacy create action
      return { state: { ...s, rules: [...s.rules, { id: nativeUuid(), process: p.process, action: p.action, enabled: true }] } };
    case 'toggleRule': return { state: { ...s, rules: s.rules.map(r => r.id === p ? { ...r, enabled: !r.enabled } : r) } };
    case 'deleteRule': return { state: { ...s, rules: s.rules.filter(r => r.id !== p) } };
    default: throw new Error('不支持的操作');
  }
}

function dispatch(op, s, input) {
  switch (op) {
    case 'initial': return initial(s, input);
    case 'config': return createConfig(s);
    case 'prepare': return prepare(s, input.method, input.p, input.testing);
    case 'parse': return { parsed: parseSubscription(input.body), usage: parseSubscriptionUsage(input.header) || parseSubscriptionUsage(input.extra) };
    case 'usage': return parseSubscriptionUsage(input);
    case 'import': return applyImport(s, input.entries, input.connected);
    case 'edit': return edit(s, input);
    case 'open': return websiteRuleUrl(s, input);
    case 'probes': {
      const ids = new Set(input);
      const selected = s.nodes.filter(n => ids.has(n.id)).map(n => ({ ...n, outbound: effectiveOutbound(s, n) }));
      if (!selected.length) throw new Error('没有可测试的节点');
      return { nodes: selected, config: createConfig({ ...s, selectedNodeId: selected[0].id }) };
    }
    default: throw new Error('不支持的操作');
  }
}

globalThis.execute = (op, state, input) => {
  try { return JSON.stringify({ result: dispatch(op, JSON.parse(state), JSON.parse(input)) }); }
  catch (error) {
    const message = String(error.message);
    return JSON.stringify({ error: /^[\u4e00-\u9fa5]/.test(message) ? message.slice(0, 200) : '本地配置或导入数据不正确' });
  }
};

