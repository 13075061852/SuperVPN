'use strict';

// Run from the repository root with Node. Matches core::tests::benchmark_loopback.
// No Electron process, external nodes or Windows writes. By default PowerShell
// measurements are separate. Opt in to include two real reads per reconnect.
const fs = require('node:fs/promises');
const net = require('node:net');
const os = require('node:os');
const path = require('node:path');
const { randomBytes } = require('node:crypto');
const { isDeepStrictEqual } = require('node:util');
const { performance } = require('node:perf_hooks');

const root = path.resolve(__dirname, path.basename(__dirname) === 'scripts' ? '..' : '../..');
const exe = path.join(root, 'resources', 'core', 'sing-box.exe');
const { createCoreSession } = require(path.join(root, 'electron', 'core-session.cjs'));
const requested = Number(process.env.SUPERVPN_BENCH_ROUNDS ?? 7);
const rounds = Number.isSafeInteger(requested) ? Math.max(1, Math.min(100, requested)) : 7;
const warmup = 1;
const readonly = process.env.SUPERVPN_BENCH_READONLY === '1';
const now = () => performance.now();
let step = '准备';
let cancelled = false;
let session;

function interrupt() {
  cancelled = true;
  session?.cancel();
}

function requireOk(value) {
  if (!value || cancelled) throw new Error('基准检查未通过');
}

function report(rowsMs, fields) {
  requireOk(rowsMs.length === rounds && rowsMs.every(row => row.every(ms => Number.isFinite(ms) && ms >= 0)));
  const result = { rounds, warmup, rowsMs };
  for (const [index, name] of fields.entries()) {
    const column = rowsMs.map(row => row[index]).sort((a, b) => a - b);
    result[name] = (column[(rounds - 1) >> 1] + column[rounds >> 1]) / 2;
  }
  return result;
}

async function loopbackPorts() {
  const servers = [net.createServer(), net.createServer()];
  try {
    for (const server of servers) {
      await new Promise((resolve, reject) => {
        server.once('error', reject);
        server.listen(0, '127.0.0.1', resolve);
      });
    }
    return servers.map(server => server.address().port);
  } finally {
    await Promise.all(servers.filter(s => s.listening).map(s => new Promise(resolve => s.close(resolve))));
  }
}

async function coreBenchmark() {
  step = '回环准备';
  requireOk(process.platform === 'win32');
  // The built-in controller uses fetch. Refuse a Node process configured to
  // route even local fetches through an environment proxy.
  requireOk(process.env.NODE_USE_ENV_PROXY !== '1' &&
    !process.execArgv.includes('--use-env-proxy') && !process.env.NODE_OPTIONS?.includes('--use-env-proxy'));
  await fs.access(exe);
  let verifySnapshot;
  if (readonly) {
    step = '代理快照只读查询';
    const { readProxy, proxyMatches } = require(path.join(root, 'electron', 'windows.cjs'));
    const snapshot = await readProxy();
    requireOk(snapshot);
    verifySnapshot = async () => requireOk(await proxyMatches(snapshot));
  }
  const [mixedPort, controllerPort] = await loopbackPorts();
  const settings = { mixedPort, bypassLan: true };
  const config = {
    log: { level: 'info', timestamp: true },
    inbounds: [{ type: 'mixed', listen: '127.0.0.1', listen_port: mixedPort }],
    route: { rules: [{ action: 'reject' }] },
    experimental: { clash_api: { default_mode: 'Rule', external_controller: '127.0.0.1:' + controllerPort } },
  };
  const original = { ProxyEnable: 0, ProxyServer: null, ProxyOverride: 'localhost', AutoConfigURL: null };
  let proxy = original;
  let sets = 0, restores = 0, matches = 0;
  const memory = {
    async readProxy() { return { ...proxy }; },
    async proxyMatches(expected) {
      if (verifySnapshot) await verifySnapshot();
      matches++;
      return isDeepStrictEqual(proxy, expected);
    },
    async setProxy(target, expected) {
      if (!isDeepStrictEqual(proxy, expected)) throw new Error('模拟代理快照已变化');
      proxy = { ...target };
      sets++;
    },
    async restoreProxy({ owned, values }) {
      if (proxy.ProxyEnable !== 1 || proxy.ProxyServer !== owned) return false;
      if (!isDeepStrictEqual(values, original)) throw new Error('模拟恢复记录不匹配');
      proxy = { ...values };
      restores++;
      return true;
    },
  };
  const rows = [];
  const folder = await fs.mkdtemp(path.join(os.tmpdir(), 'supervpn-legacy-bench-'));
  let stages;
  session = createCoreSession({
    win: memory, corePath: () => exe, dataPath: file => path.join(folder, file), controllerPort,
    // Preserve the first start's stage boundaries during the second start.
    onStage(stage) { stages[stage] ??= now(); }, onReady() {}, onStopped() {}, log() {},
  });
  try {
    for (let i = 0; i < warmup + rounds; i++) {
      step = '回环连接';
      requireOk(!session.active);
      stages = {};
      const begin = now();
      config.experimental.clash_api.secret = randomBytes(32).toString('hex');
      await session.start({ config, settings, replacing: false });
      const ready = now();
      step = '回环重连';
      config.experimental.clash_api.secret = randomBytes(32).toString('hex');
      await session.start({ config, settings, replacing: true });
      const reconnected = now();
      await session.stop();
      const end = now();
      requireOk(matches === 2 * (i + 1) && sets === i + 1 && restores === i + 1 && isDeepStrictEqual(proxy, original) &&
        !session.active && (await fs.readdir(folder)).length === 0);
      if (i >= warmup) rows.push([stages.start - begin, stages.proxy - stages.start,
        ready - stages.proxy, ready - begin, reconnected - ready, end - reconnected]);
    }
  } finally {
    await session.stop();
    session = undefined;
    await fs.rmdir(folder); // Empty, unique fixture directory only.
  }
  return report(rows, ['checkMs', 'readyMs', 'proxyMs', 'connectMs', 'reconnectMs', 'stopMs']);
}

async function windowsBenchmark() {
  // Never supply this module to createCoreSession. Only the two read APIs
  // below are used. An invalid result aborts the run without printing it.
  const { readStartupInfo, proxyMatches } = require(path.join(root, 'electron', 'windows.cjs'));
  const rows = [];
  for (let i = 0; i < warmup + rounds; i++) {
    step = '启动信息只读查询';
    requireOk(!cancelled);
    const begin = now();
    const info = await readStartupInfo();
    const startup = now() - begin;
    requireOk(info?.environment && info?.proxy && typeof info?.admin === 'boolean');
    step = '代理快照只读比对';
    const start = now();
    const first = await proxyMatches(info.proxy);
    const middle = now();
    const second = await proxyMatches(info.proxy);
    const end = now();
    requireOk(first && second);
    if (i >= warmup) rows.push([startup, middle - start, end - start]);
  }
  return report(rows, ['readStartupInfoMs', 'proxyMatchesMs', 'proxyMatchesTwiceMs']);
}

process.on('SIGINT', interrupt);
process.on('SIGTERM', interrupt);
(async () => {
  const loopback = await coreBenchmark();
  const windows = readonly ? null : await windowsBenchmark();
  console.log(JSON.stringify({ loopback, windows }));
})().catch(() => {
  // Never print a failed assertion, child command line, credential or Windows snapshot.
  console.error(cancelled ? '基准已取消' : step + '阶段未通过，未输出不完整结果');
  process.exitCode = 1;
});
