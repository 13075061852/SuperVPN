import { defaultState, parseLink } from '../shared/proxy.js';
import { removeManualNode } from '../shared/node-manager.js';
import { editNode } from '../shared/source-edits.js';
import { validateSystemMode } from '../shared/connection-mode.js';
import { setWebsiteRule, removeWebsiteRule } from '../shared/website-rules.js';
import { seedDomesticWebsiteRules } from '../shared/default-website-rules.js';
let preview = { ...seedDomesticWebsiteRules(defaultState()), session: { connected: false, startedAt: null, upSpeed: 0, downSpeed: 0, connections: 0 }, logs: [], environment: { desktop: false, admin: false, coreReady: false, version: '0.6.9' }, busy: false };
// Browser preview is intentionally ephemeral: no credentials in localStorage.
const tauri = globalThis.window?.__TAURI__;
const native = tauri && {
  async call(method, payload = null) {
    try { return await tauri.core.invoke('client', { method, payload }); }
    catch (error) { throw new Error(String(error)); }
  },
  onUpdate(callback) {
    let active = true;
    const subscription = tauri.event.listen('client-update', ({ payload }) => {
      if (active) callback(payload);
    });
    return () => {
      active = false;
      subscription.then(unlisten => unlisten());
    };
  }
};
if (native) {
  document.addEventListener('mousedown', event => {
    if (event.button !== 0 || event.defaultPrevented ||
        !event.target.closest('.titlebar,.app-name,.page-header,.nodes-heading') ||
        event.target.closest('button,input,select,textarea,a,[role="button"],.window-tools,.connection-status')) return;
    event.preventDefault();
    tauri.window.getCurrentWindow().startDragging();
  });
}
export const bridge = native || globalThis.window?.supervpn || {
  onUpdate: () => () => {},
  async call(method, p) {
    if (['checkForUpdates', 'installUpdate'].includes(method)) throw new Error('自动更新仅在安装版可用');
    if (method === 'openWebsite') throw new Error('请在 Windows 桌面客户端中使用默认浏览器打开网站');
    if (method === 'terminalProxy') throw new Error('终端环境变量仅在 Windows 桌面客户端中可设置');
    if (method === 'connect') throw new Error('当前是界面预览，不能接管网络。请运行 Windows 桌面客户端进行连接');
    if (method === 'disconnect') return structuredClone(preview);
    if (method === 'import') {
      const { prepareImportLinks } = await import('../shared/subscription.js');
      const entries = prepareImportLinks(p);
      if (entries.some(entry => entry.kind === 'subscription')) throw new Error('请在 Windows 桌面客户端中导入订阅，预览不请求订阅服务器');
      const parsed = entries.map(({ link, lineNumber }) => {
        try { return parseLink(link); } catch { throw new Error(`第 ${lineNumber} 行：节点链接不受支持或参数无效`); }
      });
      preview.nodes.push(...parsed); preview.selectedNodeId ||= parsed[0].id;
      preview.importReport = { imported: parsed.length, total: parsed.length, skipped: 0, failures: {}, secureOverrides: parsed.filter(n => n.insecureRequested).length };
    }
    if (method === 'editNode') preview = editNode(preview, p).state;
    if (method === 'editSubscription' || method === 'refreshSubscriptionUsage') throw new Error('订阅编辑与流量更新仅在 Windows 桌面客户端中可用');
    if (method === 'selectNode') preview.selectedNodeId = p;
    if (method === 'deleteNode') preview = removeManualNode(preview, p);
    if (method === 'testNodes') throw new Error('真实延迟测试仅在桌面客户端中可用');
    if (method === 'subscriptionSecurity') throw new Error('证书策略仅在 Windows 桌面客户端中可用');
    if (method === 'mode') preview.mode = validateSystemMode(p);
    if (method === 'settings') {
      if (p.autoStart) throw new Error('开机自启仅在安装后的 Windows 客户端中可用');
      if (p.mixedPort !== undefined && (!Number.isInteger(p.mixedPort) || p.mixedPort < 1024 || p.mixedPort > 65535 || p.mixedPort === 19090)) throw new Error('请输入有效端口，不能使用控制端口 19090');
      preview.settings = { ...preview.settings, ...p };
    }
    if (method === 'setWebsiteRule') preview = setWebsiteRule(preview, p);
    if (method === 'deleteWebsiteRule') preview = removeWebsiteRule(preview, p);
    if (method === 'addRule') {
      if (!/^[^\\/:*?"<>|\r\n]+\.exe$/i.test(p.process)) throw new Error('请输入有效的 .exe 程序名');
      preview.rules.push({ ...p, id: crypto.randomUUID(), enabled: true });
    }
    if (method === 'toggleRule') preview.rules = preview.rules.map(r => r.id === p ? { ...r, enabled: !r.enabled } : r);
    if (method === 'deleteRule') preview.rules = preview.rules.filter(r => r.id !== p);
    if (method === 'pickProcess') throw new Error('文件选择器仅在桌面客户端中可用，也可以手动输入程序名');
    if (method === 'clearLogs') preview.logs = [];
    return structuredClone({ ...preview, nodes: preview.nodes.map(({ outbound, ...node }) => node) });
  }
};
