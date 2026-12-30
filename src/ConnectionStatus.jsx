import React from 'react';
import { LoaderCircle, RefreshCw, AlertCircle, X } from 'lucide-react';

const actions = { connect: '正在连接', reconnect: '正在重连', automatic: '正在自动重连', switch: '正在切换线路', disconnect: '正在断开' };
const stages = { check: '检查配置', start: '启动内核', proxy: '设置系统代理', restore: '恢复系统代理' };
export const activityLabel = connection => actions[connection?.kind];

export default function ConnectionStatus({ data, busy, onAction, onNavigate }) {
  const status = data.connection;
  if (!status) return null;
  const action = activityLabel(status);
  const waiting = status.pending || action;
  const changed = data.session.connected && data.reconnectRequired;
  if (!waiting && !status.error && !changed) return null;
  const canRetry = data.session.connected ? status.canReconnect : data.selectedNodeId;
  const message = action ? [action, stages[status.stage]].filter(Boolean).join(' · ')
    : status.pending ? '设置已保存，即将自动重连' : status.error ||
      (canRetry ? '设置已更改，重连后生效' : '当前线路已变更，请手动选择');
  return <div className={`connection-progress${status.error ? ' failed' : ''}`} role="status" aria-live="polite">
    {waiting ? <LoaderCircle size={15} className="progress-spinner"/> : status.error ? <AlertCircle size={15}/> : <RefreshCw size={14}/>}
    <span title={message}>{message}</span>
    {!waiting && <button disabled={busy} onClick={() => canRetry ? onAction(data.session.connected ? 'reconnect' : 'connect') : onNavigate('nodes')}>
      {canRetry ? status.error ? '重试' : '立即重连' : '选择线路'}
    </button>}
    {status.error && <button className="dismiss-connection" aria-label="关闭重连错误" onClick={() => onAction('dismissConnectionError')}><X size={14}/></button>}
  </div>;
}
