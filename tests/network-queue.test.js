import { test } from 'node:test';
import assert from 'node:assert/strict';
import os from 'node:os';
import info from '../electron/network-info.cjs';

const direct = { connected: false, mode: 'system', port: 17890, startedAt: null, outboundMode: 'rule' };
const proxy = { ...direct, connected: true, startedAt: 123 };
const reply = ip => Response.json({ ip, country: 'Test', country_code: 'US' });
function deferred() {
  let resolve;
  const promise = new Promise(done => { resolve = done; });
  return { promise, resolve };
}
function fixture(t, overrides = {}) {
  t.mock.method(os, 'networkInterfaces', () => ({}));
  const calls = [];
  const client = {
    async setProxy(config) { calls.push(config.mode); },
    async closeAllConnections() { calls.push('close'); },
    async fetch(url, options) {
      calls.push('fetch');
      assert.equal(url, 'https://ipwho.is/');
      assert.equal(options.redirect, 'error');
      assert.equal(options.credentials, 'omit');
      assert.equal(options.cache, 'no-store');
      return reply('203.0.113.8');
    },
    ...overrides
  };
  const queue = info.createNetworkQueue({
    fromPartition(name) {
      assert.equal(name, 'supervpn-network-check');
      return client;
    }
  });
  return { ...queue, calls };
}

test('identical concurrent probes share work but a completed probe never masks a refresh', async t => {
  const { request, calls } = fixture(t);
  const first = request(proxy);
  assert.equal(request({ ...proxy }), first);
  assert.equal((await first).path, 'proxy');
  assert.equal((await request(proxy)).publicIp, '203.0.113.8');
  assert.deepEqual(calls, ['fixed_servers', 'close', 'fetch', 'fixed_servers', 'close', 'fetch']);
});

test('changing route, mode, port or connection aborts a fetch and discards even a late success', async t => {
  for (const next of [direct, { ...proxy, outboundMode: 'global' }, { ...proxy, port: 17891 }, { ...proxy, startedAt: 124 }]) {
    const started = deferred(), late = deferred();
    let count = 0;
    const { request, calls } = fixture(t, {
      async fetch(url, { signal }) {
        if (++count > 1) return reply('203.0.113.9');
        started.resolve(signal);
        return late.promise;
      }
    });
    const old = request(proxy);
    const signal = await started.promise;
    const fresh = request(next);
    assert.equal(signal.aborted, true);
    assert.deepEqual(calls, ['fixed_servers', 'close']);
    late.resolve(reply('203.0.113.7'));
    const stale = await old;
    assert.equal(stale.publicIp, null);
    assert.equal(stale.countryCode, '');
    assert.equal(stale.path, undefined);
    assert.equal((await fresh).publicIp, '203.0.113.9');
    assert.deepEqual(calls, ['fixed_servers', 'close', next.connected ? 'fixed_servers' : 'direct', 'close']);
  }
});

test('partition setup remains serialized and a superseded queued route never starts', async t => {
  const started = deferred(), release = deferred();
  const { request, calls } = fixture(t, {
    async setProxy(config) {
      calls.push(config.mode);
      started.resolve();
      await release.promise;
    }
  });
  const old = request(direct);
  await started.promise;
  const intermediate = request(proxy);
  const newest = request({ ...proxy, startedAt: 999 });
  await new Promise(resolve => setImmediate(resolve));
  assert.deepEqual(calls, ['direct']);
  release.resolve();
  assert.equal((await old).publicIp, null);
  assert.equal((await intermediate).publicIp, null);
  assert.equal((await newest).path, 'proxy');
  assert.deepEqual(calls, ['direct', 'fixed_servers', 'close', 'fetch']);
});

test('cancel interrupts a pending response body and allows a new probe on the same path', { timeout: 2000 }, async t => {
  const reading = deferred();
  let cancelled = 0, attempts = 0;
  const { request, cancel } = fixture(t, {
    async fetch() {
      if (++attempts > 1) return reply('203.0.113.10');
      return new Response(new ReadableStream({
        pull() { reading.resolve(); },
        cancel() { cancelled++; }
      }, { highWaterMark: 0 }));
    }
  });
  const old = request(proxy);
  await reading.promise;
  cancel();
  cancel();
  const fresh = request(proxy);
  assert.notEqual(old, fresh);
  assert.equal((await old).publicIp, null);
  assert.equal(cancelled, 1);
  assert.equal((await fresh).publicIp, '203.0.113.10');
});

test('cancelling before setup avoids partition access, and a setup failure does not poison retries', async t => {
  let attempts = 0;
  const { request, cancel, calls } = fixture(t, {
    async setProxy() { if (++attempts === 1) throw new Error('setup failed'); }
  });
  const old = request(direct);
  cancel();
  assert.equal((await old).publicIp, null);
  assert.equal(attempts, 0);
  await assert.rejects(request(direct), /setup failed/);
  assert.equal((await request(direct)).path, 'direct');
  assert.deepEqual(calls, ['close', 'fetch']);
});

test('legacy direct inspection still returns LAN addresses when the public check fails', async t => {
  t.mock.method(os, 'networkInterfaces', () => ({ Ethernet: [{ family: 'IPv4', address: '192.168.1.10' }] }));
  const calls = [];
  const session = { fromPartition: () => ({
    async setProxy(config) { calls.push(config.mode); },
    async closeAllConnections() {},
    async fetch() { throw new Error('offline'); }
  }) };
  const failure = await info.inspectNetwork(session, { connected: false, mode: 'system' });
  assert.equal(failure.publicIp, null);
  assert.deepEqual(failure.localIps, ['192.168.1.10']);
  const unsupported = await info.inspectNetwork(session, { connected: true, mode: 'tun' });
  assert.ok(unsupported.error);
  assert.deepEqual(calls, ['direct']);
});
