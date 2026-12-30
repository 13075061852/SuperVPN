const { createHash } = require('node:crypto');
function canonical(value) {
  if (Array.isArray(value)) return value.map(canonical);
  if (value && typeof value === 'object') return Object.fromEntries(Object.keys(value).sort().map(key => [key, canonical(value[key])]));
  return value;
}
function fingerprint(config) {
  // Only a digest remains in memory; never expose configuration or credentials.
  // Exclude per-start controller secrets, logs and an outbound mode applied live.
  const { log, experimental, ...network } = config;
  const { secret, default_mode, ...controller } = experimental?.clash_api || {};
  return createHash('sha256').update(JSON.stringify(canonical({ ...network, experimental: { ...experimental, clash_api: controller } }))).digest('hex');
}
function sameLine(state, session) {
  if (!session.connected || !session.node) return false;
  const selected = state.nodes.find(n => n.id === state.selectedNodeId);
  if (!selected) return false;
  if (selected.id === session.nodeId) return true;
  // Refreshing a subscription assigns new ids. Never follow the first fallback
  // from a deletion or a different source just because it is now selected.
  return !!session.subscriptionId && selected.subscriptionId === session.subscriptionId &&
    ['protocol', 'host', 'port', 'name'].every(key => selected[key] === session.node[key]);
}

function createReconnectTracker({ createConfig, reconnect, isBusy, setTimer = setTimeout, clearTimer = clearTimeout }) {
  let running = null, saved = null, timer = null;
  function cancel() {
    if (timer !== null) clearTimer(timer);
    timer = null;
  }
  function fire() {
    if (isBusy()) { timer = setTimer(fire, 120); return; }
    timer = null;
    return reconnect();
  }
  return {
    started(config) { cancel(); running = saved = fingerprint(config); },
    stopped() { cancel(); running = saved = null; },
    required(state, connected) {
      if (!connected || running === null) return false;
      try { return fingerprint(createConfig(state)) !== running; }
      // Removing the active subscription can leave no node for the next start.
      catch { return true; }
    },
    // Called once per persisted edit. No config generation on log or stats updates.
    saved(state, session, { enabledNow = false, schedule = true } = {}) {
      if (!session.connected || !running) return false;
      const before = saved;
      try { saved = fingerprint(createConfig(state)); }
      catch { saved = null; }
      if (!schedule || !saved || saved === running || state.settings.autoReconnect === false || !sameLine(state, session)) {
        cancel();
      } else if (enabledNow || saved !== before) {
        cancel();
        timer = setTimer(fire, 650);
      }
      return before !== saved;
    },
    get pending() { return timer !== null; },
    get needsRestart() { return running !== null && saved !== running; },
    cancel
  };
}
module.exports = { createReconnectTracker, sameLine };
