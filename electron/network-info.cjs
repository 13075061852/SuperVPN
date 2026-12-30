const os = require('node:os');
const net = require('node:net');

function localAddresses(interfaces = os.networkInterfaces()) {
  return [...new Set(Object.entries(interfaces)
    .filter(([name]) => !/loopback|supervpn|sing-box|tun|tap|vethernet|vmware|virtualbox/i.test(name))
    .flatMap(([, entries]) => (entries || []).filter(item => !item.internal && (item.family === 'IPv4' || item.family === 4) && !item.address.startsWith('169.254.')).map(item => item.address)))];
}
function parsePublicInfo(value) {
  if (!value || value.success === false || !net.isIP(value.ip)) throw new Error('无效的网络检测结果');
  return { publicIp: value.ip, country: typeof value.country === 'string' ? value.country.slice(0, 80) : '', countryCode: /^[A-Z]{2}$/.test(value.country_code || '') ? value.country_code : '' };
}
// The endpoint is fixed, HTTPS validation is left enabled, and only an IP/country
// summary is returned to the renderer. No subscription URLs or credentials leave here.
async function inspectNetwork(electronSession, { connected, mode, port, signal }) {
  signal?.throwIfAborted();
  const result = { localIps: localAddresses(), publicIp: null, country: '', countryCode: '', checkedAt: Date.now() };
  if (connected && mode !== 'system') return { ...result, error: '当前接管模式暂不支持出口检测' };
  const client = electronSession.fromPartition('supervpn-network-check');
  await client.setProxy(connected ? { mode: 'fixed_servers', proxyRules: `http=127.0.0.1:${port};https=127.0.0.1:${port}`, proxyBypassRules: '<-loopback>' } : { mode: 'direct' });
  signal?.throwIfAborted();
  await client.closeAllConnections();
  const timeout = AbortSignal.timeout(8000);
  const requestSignal = signal ? AbortSignal.any([signal, timeout]) : timeout;
  let reader;
  const cancelBody = async () => { try { await reader.cancel(); } catch { /* Already closed. */ } };
  try {
    requestSignal.throwIfAborted();
    const response = await client.fetch('https://ipwho.is/', { signal: requestSignal, credentials: 'omit', cache: 'no-store', redirect: 'error' });
    requestSignal.throwIfAborted();
    if (!response.ok) throw new Error('检测服务暂不可用');
    reader = response.body.getReader();
    requestSignal.addEventListener('abort', cancelBody, { once: true });
    let body = '', size = 0;
    const decoder = new TextDecoder();
    while (true) {
      const { done, value } = await reader.read(); if (done) break;
      size += value.byteLength;
      if (size > 32768) { await reader.cancel(); throw new Error('检测响应过大'); }
      body += decoder.decode(value, { stream: true });
    }
    requestSignal.throwIfAborted();
    body += decoder.decode();
    return { ...result, ...parsePublicInfo(JSON.parse(body)), path: connected ? 'proxy' : 'direct' };
  } catch { return { ...result, error: '检测失败，点击重试' }; }
  finally { requestSignal.removeEventListener('abort', cancelBody); }
}

// All probes share one Electron partition. Its proxy setup is not abortable,
// so even a cancelled probe must relinquish the partition before the next one.
function createNetworkQueue(electronSession) {
  let latest;
  function cancel() { latest?.controller.abort(); }
  function request({ connected, mode, port, startedAt, outboundMode }) {
    const key = JSON.stringify([connected, mode, port, startedAt, outboundMode]);
    if (latest?.key === key && !latest.controller.signal.aborted) return latest.promise;
    cancel();
    const job = { key, controller: new AbortController() };
    const { signal } = job.controller;
    async function run() {
      try {
        const result = await inspectNetwork(electronSession, { connected, mode, port, signal });
        if (!signal.aborted) return result;
      } catch (error) {
        if (!signal.aborted) throw error;
      } finally {
        if (latest === job) latest = undefined;
      }
      return { localIps: [], publicIp: null, country: '', countryCode: '', checkedAt: Date.now(), error: '检测已取消，点击重试' };
    }
    job.promise = (latest?.promise ?? Promise.resolve()).then(run, run);
    latest = job;
    return job.promise;
  }
  return { request, cancel };
}
module.exports = { localAddresses, parsePublicInfo, inspectNetwork, createNetworkQueue };
