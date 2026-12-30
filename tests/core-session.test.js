import { test } from 'node:test';
import assert from 'node:assert/strict';
import { EventEmitter } from 'node:events';
import { existsSync } from 'node:fs';
import fs from 'node:fs/promises';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import { randomBytes } from 'node:crypto';
import { isDeepStrictEqual } from 'node:util';
import { createCoreSession, waitForCore } from '../electron/core-session.cjs';

const original = { ProxyEnable: 0, ProxyServer: null, ProxyOverride: 'localhost', AutoConfigURL: null };
function deferred() {
  let resolve;
  const promise = new Promise(done => { resolve = done; });
  return { promise, resolve };
}
function fakeProcess(pid) {
  const proc = Object.assign(new EventEmitter(), {
    pid, exitCode: null, signalCode: null, stdout: new EventEmitter(), stderr: new EventEmitter(),
    finish(code) { this.exitCode = code; this.emit('exit', code); },
    kill() { this.finish(0); }
  });
  return proc;
}
async function fixture(t, overrides = {}) {
  const root = await fs.mkdtemp(path.join(os.tmpdir(), 'supervpn-test-session-'));
  t.after(() => fs.rm(root, { recursive: true, force: true }));
  const dataPath = name => path.join(root, name);
  const backup = async () => JSON.parse(await fs.readFile(dataPath('proxy-recovery.json'), 'utf8'));
  const f = { proxy: original, children: [], events: [], ready: [], logs: [], backup, dataPath, files: () => fs.readdir(root) };
  const win = f.win = {
    async readProxy() { f.events.push('read'); return f.proxy; },
    async proxyMatches(expected) { f.events.push('matches'); return isDeepStrictEqual(expected, f.proxy); },
    async setProxy(target, expected) {
      assert.deepEqual(expected, f.proxy);
      const saved = await backup();
      assert.equal(saved.owned, target.ProxyServer);
      assert.deepEqual(saved.values, original);
      f.events.push('set');
      f.proxy = target;
    },
    async restoreProxy({ owned, values }) {
      f.events.push('restore');
      if (owned !== f.proxy.ProxyServer || f.proxy.ProxyEnable !== 1) return false;
      f.proxy = values;
      return true;
    }
  };
  const session = f.session = createCoreSession({
    dataPath, win, controllerPort: 19090, corePath: () => 'mock-core',
    onStage: stage => f.events.push(stage),
    onReady: (config, node) => { f.events.push('ready'); f.ready.push(node.id); },
    onStopped: () => f.events.push('stopped'),
    log: message => f.logs.push(message),
    launch: () => {
      const child = fakeProcess(f.children.length + 1);
      f.children.push(child);
      return child;
    },
    check: async () => {}, available: async () => {},
    probe: async () => ({ version: 'mock' }),
    ...overrides
  });
  f.start = (id = 'first', mixedPort = 17890, bypassLan = true, startupProxy) => session.start({
    config: { experimental: { clash_api: { secret: randomBytes(16).toString('hex') } } },
    settings: { mixedPort, bypassLan }, activeNode: { id }, replacing: id !== 'first', startupProxy
  });
  return f;
}

test('start waits for the controller and durable proxy snapshot, stop restores exactly once', async t => {
  const started = deferred(), release = deferred();
  const f = await fixture(t, { probe: async (port, secret, endpoint) => {
    started.resolve([port, endpoint, Boolean(secret)]);
    return release.promise;
  } });
  const starting = f.start();
  assert.deepEqual(await started.promise, [19090, '/version', true]);
  assert.equal(f.session.active, null);
  assert.equal(f.proxy, original);
  assert.deepEqual(f.ready, []);
  release.resolve({ version: 'mock' });
  await starting;
  assert.deepEqual(f.events, ['check', 'read', 'start', 'proxy', 'set', 'ready']);
  assert.equal(f.session.active.proc, f.children[0]);
  await Promise.all([f.session.stop(), f.session.stop()]);
  assert.equal(f.session.active, null);
  assert.deepEqual(f.proxy, original);
  assert.equal(f.events.filter(e => e === 'restore').length, 1);
  assert.deepEqual(await f.files(), []);
});

test('a split startup log wakes the next probe but cannot replace a version response', async t => {
  const first = deferred(), version = deferred();
  const probes = [];
  const f = await fixture(t, { probe: async (_, secret, endpoint) => {
    probes.push(endpoint);
    if (probes.length === 1) {
      first.resolve();
      return {};
    }
    return version.promise;
  } });
  const starting = f.start();
  await first.promise;
  const { stderr } = f.children[0];
  stderr.emit('data', Buffer.from('\x1b[32mINFO\x1b[0m sing-box st'));
  stderr.emit('data', Buffer.from('arted (0.12s)\r\n'));
  // Allow the abort and retry microtasks to run without advancing a retry timer.
  await new Promise(resolve => setImmediate(resolve));
  assert.deepEqual(probes, ['/version', '/version']);
  assert.equal(f.session.active, null);
  assert.equal(f.proxy, original);
  assert.deepEqual(f.ready, []);
  version.resolve({ version: 'mock' });
  await starting;
  assert.deepEqual(f.ready, ['first']);
  await f.session.stop();
});

test('a fresh startup proxy snapshot skips a read but external edits still prevent a takeover', async t => {
  const f = await fixture(t);
  await f.start('first', 17890, true, original);
  assert.equal(f.events.includes('read'), false);
  await f.session.stop();
  const external = f.proxy = { ...original, ProxyServer: '127.0.0.1:17890', ProxyEnable: 1, ProxyOverride: 'external' };
  f.win.setProxy = async (_, expected) => {
    assert.deepEqual(expected, original);
    throw Object.assign(new Error('changed'), { code: 'PROXY_CHANGED' });
  };
  await assert.rejects(f.start('first', 17890, true, original), /changed/);
  assert.equal(f.proxy, external);
  assert.equal(f.session.active, null);
  assert.deepEqual(await f.files(), []);
});

test('invalid replacement config and unavailable port preserve the original session and files', async t => {
  let reject = false;
  const f = await fixture(t, {
    check: async () => { if (reject) throw new Error('invalid'); },
    available: async port => { if (port === 17891) throw new Error('busy'); }
  });
  await f.start();
  const active = f.session.active, files = await f.files(), target = f.proxy;
  reject = true;
  await assert.rejects(f.start('invalid'), /检查失败/);
  reject = false;
  await assert.rejects(f.start('other', 17891), /busy/);
  assert.equal(f.session.active, active);
  assert.equal(active.proc.exitCode, null);
  assert.equal(f.proxy, target);
  assert.deepEqual(await f.files(), files);
  await f.session.stop();
});

test('a preexisting file at the next staging path is neither overwritten nor deleted', async t => {
  const f = await fixture(t);
  const file = f.dataPath(`runtime-${process.pid}-core-1.json`);
  await fs.writeFile(file, 'unrelated test data');
  await assert.rejects(f.start(), { code: 'EEXIST' });
  assert.equal(await fs.readFile(file, 'utf8'), 'unrelated test data');
  assert.equal(f.children.length, 0);
});

test('replacement port lost after the old process stops restores the original proxy', async t => {
  let occupied = false;
  const f = await fixture(t, { available: async port => {
    if (occupied && port === 17890) throw new Error('port busy');
  } });
  await f.start();
  occupied = true;
  await assert.rejects(f.start('second'), /port busy/);
  assert.equal(f.session.active, null);
  assert.equal(f.children.length, 1);
  assert.deepEqual(f.ready, ['first']);
  assert.deepEqual(f.proxy, original);
  assert.deepEqual(await f.files(), []);
});

test('same port replacement reloads the core without restoring or rewriting the proxy', async t => {
  const f = await fixture(t);
  await f.start();
  const old = f.session.active, saved = await f.backup();
  await f.start('second');
  assert.equal(old.proc.exitCode, 0);
  assert.equal(existsSync(old.file), false);
  assert.notEqual(f.session.active.file, old.file);
  assert.deepEqual(f.ready, ['first', 'second']);
  assert.deepEqual(f.events.filter(e => ['read', 'set', 'restore'].includes(e)), ['read', 'set']);
  assert.deepEqual(await f.backup(), saved);
  old.proc.emit('error', new Error('late'));
  old.proc.stderr.emit('data', 'late\n');
  assert.equal(f.session.active.proc, f.children[1]);
  assert.deepEqual(f.logs, []);
  await f.session.stop();
  assert.deepEqual(f.proxy, original);
});

test('changing LAN bypass updates the existing proxy, changing port transfers ownership', async t => {
  const f = await fixture(t);
  await f.start();
  const saved = await f.backup(), bypass = f.proxy.ProxyOverride;
  await f.start('no-bypass', 17890, false);
  assert.notEqual(f.proxy.ProxyOverride, bypass);
  assert.deepEqual(await f.backup(), saved);
  await f.start('new-port', 17891, false);
  assert.equal(f.proxy.ProxyServer, '127.0.0.1:17891');
  assert.deepEqual(f.events.filter(e => ['set', 'restore'].includes(e)), ['set', 'set', 'restore', 'set']);
  await f.session.stop();
  assert.deepEqual(f.proxy, original);
  assert.deepEqual(await f.files(), []);
});

test('external proxy change blocks replacement and is never overwritten by disconnect', async t => {
  const f = await fixture(t);
  await f.start();
  const external = f.proxy = { ...f.proxy, ProxyServer: '127.0.0.1:17899' };
  await assert.rejects(f.start('second'), /代理.*修改|代理.*变更/);
  assert.equal(f.session.active.proc, f.children[0]);
  await f.session.stop();
  assert.equal(f.proxy, external);
  assert.deepEqual(await f.files(), []);
});

test('an external takeover during the new controller probe prevents publishing a successful restart', async t => {
  const external = { ...original, ProxyEnable: 1, ProxyServer: '127.0.0.1:17899' };
  const f = await fixture(t, { probe: async () => {
    if (f.children.length > 1) f.proxy = external;
    return { version: 'test' };
  } });
  await f.start();
  await assert.rejects(f.start('second'), /系统代理/);
  assert.equal(f.proxy, external);
  assert.deepEqual(f.ready, ['first']);
  assert.equal(f.session.active, null);
  assert.deepEqual(await f.files(), []);
});

test('cancel during replacement validation leaves the active process untouched', async t => {
  const started = deferred();
  let checking = false;
  const f = await fixture(t, { check: async (_, args, { signal }) => {
    if (!checking) return;
    started.resolve();
    await new Promise(resolve => signal.addEventListener('abort', resolve, { once: true }));
  } });
  await f.start();
  checking = true;
  const replacing = f.start('second');
  await started.promise;
  f.session.cancel();
  await assert.rejects(replacing, /取消/);
  assert.equal(f.session.active.proc, f.children[0]);
  assert.deepEqual(f.ready, ['first']);
  await f.session.stop();
});

test('startup exit during controller polling prevents proxy takeover', async t => {
  const started = deferred();
  const f = await fixture(t, { probe: async (_, secret, endpoint, signal) => {
    started.resolve();
    await new Promise(resolve => signal.addEventListener('abort', resolve, { once: true }));
  } });
  const starting = f.start();
  await started.promise;
  f.children[0].finish(1);
  await assert.rejects(starting);
  assert.equal(f.session.active, null);
  assert.equal(f.events.includes('set'), false);
  assert.deepEqual(f.ready, []);
  assert.deepEqual(await f.files(), []);
});

for (const interrupt of ['exit', 'stop', 'write failure']) {
  test(`${interrupt} during proxy setup never publishes success and rolls back ownership`, async t => {
    const f = await fixture(t);
    const started = deferred(), release = deferred(), write = f.win.setProxy;
    f.win.setProxy = async (...args) => {
      started.resolve();
      await release.promise;
      await write(...args);
      if (interrupt === 'write failure') throw new Error('verification failed');
    };
    const starting = f.start();
    await started.promise;
    if (interrupt === 'exit') f.children[0].finish(1);
    const stop = interrupt === 'stop' ? f.session.stop() : null;
    release.resolve();
    await assert.rejects(starting);
    await stop;
    assert.equal(f.session.active, null);
    assert.deepEqual(f.ready, []);
    assert.deepEqual(f.proxy, original);
    assert.deepEqual(await f.files(), []);
  });
}

test('unexpected exit clears active state synchronously and serializes cleanup before a new start', async t => {
  const f = await fixture(t);
  await f.start();
  f.children[0].finish(1);
  assert.equal(f.session.active, null);
  await f.start();
  assert.equal(f.session.active.proc, f.children[1]);
  assert.deepEqual(f.events.filter(e => ['stopped', 'set', 'restore'].includes(e)), ['set', 'stopped', 'restore', 'set']);
  await f.session.stop();
  assert.deepEqual(await f.files(), []);
});

test('failed restoration retains only recovery data and is retried before the next start', async t => {
  const f = await fixture(t);
  await f.start();
  const restore = f.win.restoreProxy;
  f.win.restoreProxy = async () => { throw new Error('mock unavailable'); };
  await assert.rejects(f.session.stop(), /unavailable/);
  assert.equal(f.session.active, null);
  assert.deepEqual(await f.files(), ['proxy-recovery.json']);
  await assert.rejects(f.start(), /unavailable/);
  assert.equal(f.children.length, 1);
  f.win.restoreProxy = restore;
  await f.start();
  await f.session.stop();
  assert.deepEqual(f.proxy, original);
  assert.deepEqual(await f.files(), []);
});

test('controller readiness rejects missing versions, respects timeout and abort', async () => {
  const abort = new AbortController();
  await assert.rejects(waitForCore(async () => ({}), abort.signal, 40), /超时/);
  abort.abort(new Error('cancelled'));
  await assert.rejects(waitForCore(async () => assert.fail('cancelled probe ran'), abort.signal), /cancelled/);
});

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
    await Promise.all(servers.map(server => new Promise(resolve => server.close(resolve))));
  }
}

const core = path.resolve('resources/core/sing-box.exe');
test('isolated loopback core starts, reports stats and stops with only a simulated Windows proxy', {
  skip: process.platform !== 'win32' || !existsSync(core), timeout: 30000
}, async t => {
  const [mixedPort, controllerPort] = await loopbackPorts();
  const f = await fixture(t, {
    controllerPort, corePath: () => core, check: undefined, available: undefined, probe: undefined, launch: undefined
  });
  const config = {
    log: { disabled: true },
    inbounds: [{ type: 'mixed', listen: '127.0.0.1', listen_port: mixedPort }],
    route: { rules: [{ action: 'reject' }] },
    experimental: { clash_api: { external_controller: `127.0.0.1:${controllerPort}`, secret: randomBytes(24).toString('hex') } }
  };
  try {
    await f.session.start({ config, settings: { mixedPort, bypassLan: true }, activeNode: { id: 'local-only' } });
    assert.equal(f.session.active.port, mixedPort);
    assert.equal(f.proxy.ProxyServer, `127.0.0.1:${mixedPort}`);
    const stats = await f.session.stats();
    assert.equal(typeof stats.downloadTotal, 'number');
    assert.equal(typeof stats.uploadTotal, 'number');
  } finally {
    await f.session.stop();
  }
  assert.equal(f.session.active, null);
  assert.deepEqual(f.proxy, original);
  assert.deepEqual(await f.files(), []);
});
