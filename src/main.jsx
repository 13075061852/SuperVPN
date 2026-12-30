import React, { useEffect, useId, useRef, useState } from 'react';
import { createRoot } from 'react-dom/client';
import { Power, Gauge, Folder, Network, Server, Settings, Plus, Check, Terminal, Trash2, MonitorCog, Shield } from 'lucide-react';
import { bridge } from './bridge';
import NodeManager from './NodeManager';
import Dashboard from './Dashboard';
import Profiles from './Profiles';
import SecurityOptions from './SecurityOptions';
import TerminalProxySettings from './TerminalProxySettings';
import { UpdateSidebar, UpdateNotice } from './Updates';
import SourceDetails from './SourceDetails';
import WindowPin from './WindowPin';
import Routing from './Routing';
import { readAutoConnect, writeAutoConnect, startupConnection } from './startup-connection.js';
import { nodeSourceGroup, selectedSource } from './source-groups.js';
import { createOptimisticNodeSwitch } from './node-switch.js';
import ConnectionStatus from './ConnectionStatus';
import './styles.css';
import './connection.css';

const navigation = [{ id: 'overview', label: '仪表盘', icon: Gauge }, { id: 'nodes', label: '线路选择', icon: Server }, { id: 'profiles', label: '节点导入', icon: Folder }, { id: 'rules', label: '分流控制', icon: Network }, { id: 'logs', label: '日志', icon: Terminal }, { id: 'settings', label: '设置', icon: Settings }];
const actionNames = { proxy: '代理', direct: '直连', reject: '拦截' };
function Mark() { return <svg width="28" height="28" viewBox="0 0 28 28" fill="none" aria-hidden="true"><path d="M24 5 L11 5 L5 14 L18 14 L12 23 L4 23" stroke="currentColor" strokeWidth="3" strokeLinejoin="round"/><path d="M19 5 L24 5 L24 10 M9 23 L4 23 L4 18" stroke="currentColor" strokeWidth="2" strokeLinejoin="round"/></svg>; }
function Toggle({ checked, onChange, label, disabled }) { return <button className={`toggle ${checked ? 'on' : ''}`} role="switch" aria-checked={checked} aria-label={label} onClick={onChange} disabled={disabled}><span/></button>; }
function CloseIcon() { return <svg width="14" height="14" viewBox="0 0 14 14" fill="none" aria-hidden="true"><path d="m3 3 8 8M11 3l-8 8" stroke="currentColor" strokeWidth="1.2"/></svg>; }
function Dialog({ children, onClose, title, blocked }) {
  const ref = useRef(null), closeRef = useRef(onClose), [closing, setClosing] = useState(false);
  const titleId = useId();
  closeRef.current = onClose;
  const dismiss = () => { if (!blocked) setClosing(true); };
  const focusable = () => [...ref.current.querySelectorAll('button:not(:disabled),input:not(:disabled),textarea:not(:disabled),select:not(:disabled)')];
  useEffect(() => {
    const previous = document.activeElement;
    const first = ref.current.querySelector('textarea:not(:disabled)') || ref.current.querySelector('input:not(:disabled)');
    (first || focusable()[0] || ref.current).focus();
    return () => previous?.focus();
  }, []);
  useEffect(() => {
    if (!ref.current.contains(document.activeElement)) ref.current.focus();
  }, [blocked]);
  useEffect(() => { if (!closing) return; const timer = setTimeout(() => closeRef.current(), matchMedia('(prefers-reduced-motion: reduce)').matches ? 0 : 130); return () => clearTimeout(timer); }, [closing]);
  function handleKey(e) {
    if (e.key === 'Escape') { e.preventDefault(); dismiss(); }
    if (e.key !== 'Tab') return;
    const list = focusable(), first = list[0], last = list.at(-1);
    const outsideList = !list.includes(document.activeElement);
    if (outsideList || (e.shiftKey ? document.activeElement === first : document.activeElement === last)) {
      e.preventDefault();
      (e.shiftKey ? last : first)?.focus();
    }
  }
  return <div className={`dialog-backdrop${closing ? ' leaving' : ''}`} onMouseDown={e => { if (e.target === e.currentTarget) dismiss(); }}>
    <section ref={ref} tabIndex={-1} onKeyDown={handleKey} className="dialog" role="dialog" aria-modal="true" aria-labelledby={titleId}>
      <header>
        <h2 id={titleId}>{title}</h2>
        <button className="icon-button" aria-label="关闭对话框" disabled={blocked} onClick={dismiss}><CloseIcon/></button>
      </header>
      {children}
    </section>
  </div>;
}
function App() {
  const [data, setData] = useState(null), [{ page, direction }, navigate] = useState({ page: 'overview', direction: 'none' }), [nodeGroup, setNodeGroup] = useState(() => { try { return window.localStorage.getItem('supervpn.selectedSource'); } catch { return null; } }), [securityTarget, setSecurityTarget] = useState(null), [editorTarget, setEditorTarget] = useState(null), [modal, setModal] = useState(null), [error, setError] = useState(''), [pending, setPending] = useState(false), [now, setNow] = useState(Date.now());
  const index = id => navigation.findIndex(item => item.id === id);
  function setPage(next) {
    navigate(current => current.page === next ? current : {
      page: next, direction: index(next) > index(current.page) ? 'forward' : 'backward'
    });
  }
  const [pendingNodeId, setPendingNodeId] = useState(null), nodeSwitch = useRef(null);
  if (!nodeSwitch.current) nodeSwitch.current = createOptimisticNodeSwitch({ request: id => call('selectNode', id), onPending: setPendingNodeId });
  const [links, setLinks] = useState(''), [importName, setImportName] = useState(''), [process, setProcess] = useState(''), [action, setAction] = useState('direct');
  useEffect(() => { if (nodeGroup) { try { window.localStorage.setItem('supervpn.selectedSource', nodeGroup); } catch { /* Selection must work without storage. */ } } }, [nodeGroup]);
  const [autoConnect, setAutoConnect] = useState(() => { try { return readAutoConnect(window.localStorage); } catch { return false; } });
  useEffect(() => { bridge.call('get').then(value => { setData(value); return startupConnection({ data: value, enabled: autoConnect, storage: window.sessionStorage, connect: () => call('connect') }); }).catch(e => setError(e.message)); const off = bridge.onUpdate(setData); const timer = setInterval(() => setNow(Date.now()), 1000); return () => { off(); clearInterval(timer); }; }, []);
  async function call(method, payload) {
    const control = method === 'minimize' || method === 'close';
    if (!control) { setPending(true); setError(''); }
    try { const result = await bridge.call(method, payload); if (!control && result?.settings) setData(result); return result; }
    catch (e) {
      if (method === 'selectNode' || method === 'editNode') {
        // Failure may occur after stopping the core. Read actual state rather
        // than pretending that either node is still connected.
        try { const actual = await bridge.call('get'); if (actual?.settings) setData({ ...actual, busy: false }); } catch { /* Keep last authoritative broadcast if unavailable. */ }
      }
      setError(e.message.replace(/^Error invoking remote method '[^']+': (Error: )?/, '')); return null;
    }
    finally { if (!control) setPending(false); }
  }
  if (!data) return <div className="loading" role="status"><span className="brand-mark"><Mark/></span>{error || '正在启动 SuperVPN…'}</div>;
  const { session, settings, environment: env } = data;
  const busy = pending || data.busy, editLocked = busy || (session.connected && !env.autoReconnect);
  const elapsed = session.startedAt ? Math.max(0, Math.floor((now - session.startedAt) / 1000)) : 0;
  const duration = `${Math.floor(elapsed / 3600).toString().padStart(2, '0')}:${Math.floor(elapsed % 3600 / 60).toString().padStart(2, '0')}:${(elapsed % 60).toString().padStart(2, '0')}`;
  const setting = (key, value) => call('settings', { [key]: value });
  function openImport() { setError(''); setLinks(''); setImportName(''); setModal('import'); }
  function openRule() { setError(''); setProcess(''); setAction('direct'); setModal('rule'); }
  function openSecurity(subscription) { setError(''); setSecurityTarget(subscription); }
  function openEditor(target) { setError(''); setEditorTarget(target); }
  function closeEditor() { setEditorTarget(null); setError(''); }
  function openSource(id) { closeEditor(); setNodeGroup(id); setPage('nodes'); }
  async function applySecurity(allowInsecure, confirmed) {
    const subscriptionId = securityTarget.id;
    const result = await call('subscriptionSecurity', { subscriptionId, allowInsecure, confirmed });
    if (result) {
      setSecurityTarget(null); setNodeGroup(subscriptionId); setPage('nodes');
      await call('testNodes', result.nodes.filter(n => n.subscriptionId === subscriptionId).map(n => n.id));
    }
  }
  return <div className="desktop">
    <div className="workspace">
      <aside className="rail"><span className="app-name"><span className="brand-mark"><Mark/></span>Super<span className="brand-suffix">VPN</span></span><nav aria-label="主导航" style={{ '--nav-index': index(page) }}>{navigation.map(({ id, label, icon: Icon }) => <button key={id} className={page === id ? 'active' : ''} title={label} aria-label={label} aria-current={page === id ? 'page' : undefined} onClick={() => { setPage(id); setError(''); }}><span className="rail-icon"><Icon size={20} strokeWidth={1.7}/></span><span className="rail-label">{label}</span></button>)}</nav><UpdateSidebar data={data} busy={busy} onAction={call}/></aside>
      <header className="titlebar" aria-label="窗口控制"><ConnectionStatus data={data} busy={busy} onAction={call} onNavigate={setPage}/><div className="window-tools">{env.desktop && <><WindowPin windowState={data.windowState} onUpdate={setData} onError={setError}/><button className="window-button" title="最小化" aria-label="最小化" onClick={() => call('minimize')}><svg width="14" height="14"><path d="M3 7h8" stroke="currentColor"/></svg></button><button className="window-button close" title={settings.closeToTray ? '关闭到托盘' : '关闭窗口'} aria-label="关闭窗口" onClick={() => call('close')}><CloseIcon/></button></>}</div></header>
      <UpdateNotice data={data} busy={busy} onAction={call}/>
      <main key={page} data-direction={direction} className={page === 'overview' ? 'dashboard-page' : page === 'nodes' ? 'nodes-page' : page === 'profiles' ? 'profiles-main' : page === 'logs' ? 'logs-page' : ''}>
        {error && !modal && !securityTarget && !editorTarget && <div className="error" role="alert"><span>{error}</span><button className="icon-button" aria-label="关闭提示" onClick={() => setError('')}><CloseIcon/></button></div>}
        {page === 'overview' && <Dashboard data={data} busy={busy} onAction={call} onSetting={setting} onNavigate={setPage} onImport={openImport} duration={duration}/>}
        {page === 'nodes' && <NodeManager onEdit={openEditor} data={data} pendingNodeId={pendingNodeId} preferredGroup={selectedSource(data, nodeGroup)} busy={busy} onSecurity={openSecurity} onAction={(method, payload) => method === 'selectNode' ? nodeSwitch.current(payload) : call(method, payload)} onImport={openImport}/>}
        {page === 'profiles' && <Profiles selectedGroup={selectedSource(data, nodeGroup)} data={data} busy={busy} managing={!!editorTarget} onManage={openEditor} onImport={openImport} onAction={call} onOpen={openSource}/>}
        {page === 'rules' && <Routing data={data} busy={busy} onAction={call}/>}
        {page === 'logs' && <><PageHeader title="日志"><button className="button quiet" disabled={busy || !data.logs.length} onClick={() => call('clearLogs')}>清空</button></PageHeader>{!data.logs.length ? <Empty icon={Terminal} text="暂无运行记录"/> : <div className="log-list">{[...data.logs].reverse().map((l, i) => <div className={`log-entry ${l.level}`} key={`${l.time}-${i}`}><time>{new Date(l.time).toLocaleTimeString('zh-CN', { hour12: false })}</time><span className="log-level">{l.level}</span><code>{l.message}</code></div>)}</div>}</>}
        {page === 'settings' && <><PageHeader title="设置"/><div className="settings-section"><h3>启动与后台</h3>
          <Setting title="启动后自动连接"><Toggle label="启动后自动连接" checked={autoConnect} disabled={busy || !env.desktop} onChange={() => { try { writeAutoConnect(window.localStorage, !autoConnect); setAutoConnect(!autoConnect); } catch (e) { setError(e.message); } }}/></Setting>
          <Setting title="更改设置后自动重连" hint="连接中修改分流规则、局域网直连或本地端口时生效"><Toggle label="更改设置后自动重连" checked={settings.autoReconnect !== false && !!env.autoReconnect} disabled={busy || !env.autoReconnect} onChange={() => setting('autoReconnect', settings.autoReconnect === false)}/></Setting>
          <Setting title="开机自启"><Toggle label="开机自启" checked={settings.autoStart} disabled={editLocked} onChange={() => setting('autoStart', !settings.autoStart)}/></Setting>
          <Setting title="静默启动"><Toggle label="静默启动" checked={settings.silentStart} disabled={editLocked} onChange={() => setting('silentStart', !settings.silentStart)}/></Setting>
          <Setting title="关闭后驻留托盘"><Toggle label="关闭后驻留托盘" checked={settings.closeToTray} disabled={editLocked} onChange={() => setting('closeToTray', !settings.closeToTray)}/></Setting></div>
        <div className="settings-section"><h3>网络</h3>
          <Setting title="接管方式"><span>系统代理</span></Setting>
          <Setting title="局域网直连"><Toggle label="局域网直连" checked={settings.bypassLan} disabled={editLocked} onChange={() => setting('bypassLan', !settings.bypassLan)}/></Setting>
          <Setting title="本地端口" hint={data.terminalProxy?.enabled ? '关闭终端代理后可修改' : undefined}><input className="port-input" type="number" min="1024" max="65535" key={settings.mixedPort} aria-label="本地代理端口" defaultValue={settings.mixedPort} disabled={editLocked || data.terminalProxy?.enabled} onKeyDown={e => {
          if (e.key === 'Escape') e.currentTarget.value = settings.mixedPort;
          if (e.key === 'Enter' || e.key === 'Escape') e.currentTarget.blur();
        }} onBlur={async e => {
          const field = e.currentTarget, port = Number(field.value);
          if (port !== settings.mixedPort && !await setting('mixedPort', port)) field.value = settings.mixedPort;
        }}/></Setting></div><TerminalProxySettings data={data} busy={busy} onAction={call}/></>}
      </main>

    </div>
    {editorTarget && <Dialog title={editorTarget.kind === 'subscription' ? '订阅信息' : '节点信息'} blocked={busy} onClose={closeEditor}>
      <SourceDetails key={`${editorTarget.kind}:${editorTarget.item.id}`} target={editorTarget} data={data} busy={busy} error={error} onAction={call} onClose={closeEditor}/>
    </Dialog>}
    {securityTarget && <Dialog title="订阅连接兼容性" blocked={pending} onClose={() => { setSecurityTarget(null); setError(''); }}><SecurityOptions key={securityTarget.id} subscription={securityTarget} connected={session.connected} pending={pending} error={error} onApply={applySecurity} onCancel={() => { setSecurityTarget(null); setError(''); }}/></Dialog>}
    {modal && <Dialog title={modal === 'import' ? '导入' : '添加程序'} blocked={pending} onClose={() => { setModal(null); setError(''); }}><form onKeyDown={e => { if (e.key === 'Enter' && (e.nativeEvent.isComposing || e.nativeEvent.keyCode === 229)) e.preventDefault(); }} onSubmit={async e => {
      e.preventDefault();
      const method = modal === 'import' ? 'import' : 'addRule';
      const payload = modal === 'import' ? { content: links, name: importName } : { process: process.trim(), action };
      const result = await call(method, payload);
      if (result) {
        if (modal === 'import') {
          const oldIds = new Set(data.nodes.map(node => node.id));
          const added = result.nodes.filter(node => !oldIds.has(node.id));
          const { subscriptionId, subscriptionIds = [] } = result.importReport || {};
          setNodeGroup(subscriptionId || (added.length === 1 ? nodeSourceGroup(added[0].id) : 'manual'));
          setPage(subscriptionIds.length > 1 || (subscriptionId && added.some(node => !node.subscriptionId)) ? 'profiles' : 'nodes');
        }
        setModal(null); setLinks('');
      }
    }}>{modal === 'import' ? <>
      <label htmlFor="subscription-name">名称（可选）</label>
      <input id="subscription-name" className="subscription-name-input" placeholder="例如：工作线路" maxLength={120} value={importName} onChange={e => setImportName(e.target.value)}/>
      <label htmlFor="import-source">链接</label>
      <textarea id="import-source" className="import-source-input" required placeholder="粘贴订阅地址或节点链接，每行一条" spellCheck="false" maxLength={262144} value={links} onChange={e => setLinks(e.target.value)}/>
    </> : <><label htmlFor="program">程序</label><div className="program-input"><input id="program" placeholder="chrome.exe" required value={process} onChange={e => setProcess(e.target.value)}/><button type="button" className="button" disabled={pending} onClick={async () => { const value = await call('pickProcess'); if (typeof value === 'string') setProcess(value); }}>浏览</button></div><label htmlFor="path">网络路径</label><div className="route-options" id="path">{Object.entries(actionNames).map(([id, name]) => <button type="button" aria-pressed={action === id} key={id} className={action === id ? 'selected' : ''} onClick={() => setAction(id)}>{name}{action === id && <Check size={13}/>}</button>)}</div></>}{error && <div className="form-error" role="alert">{error}</div>}<div className="dialog-actions"><button type="button" className="button quiet" disabled={pending} onClick={() => { setModal(null); setError(''); }}>取消</button><button className="button primary" disabled={pending}>{pending ? '处理中…' : modal === 'import' ? '导入' : '添加'}</button></div></form></Dialog>}
  </div>;
}
function PageHeader({ title, count, children }) { return <div className="page-header"><h1>{title}{count !== undefined && <span>{count}</span>}</h1><div>{children}</div></div>; }
function Empty({ icon: Icon, text, action, onClick, disabled }) { return <div className="empty-state"><Icon size={30} strokeWidth={1.3}/><p>{text}</p>{action && <button className="button" disabled={disabled} onClick={onClick}><Plus size={14}/>{action}</button>}</div>; }
function Setting({ title, hint, children }) { return <div className="setting-row"><div><span>{title}</span>{hint && <small>{hint}</small>}</div>{children}</div>; }
createRoot(document.getElementById('root')).render(<App/>);
