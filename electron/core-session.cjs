const fs = require('node:fs/promises');
const net = require('node:net');
const { spawn, execFile } = require('node:child_process');
const { promisify } = require('node:util');
const { setTimeout: delay } = require('node:timers/promises');
const exec = promisify(execFile);

function proxySettings(settings) {
  return {
    ProxyEnable: 1, ProxyServer: `127.0.0.1:${settings.mixedPort}`,
    ProxyOverride: settings.bypassLan ? '<local>;localhost;127.*;10.*;192.168.*;172.16.*;172.17.*;172.18.*;172.19.*;172.2?.*;172.30.*;172.31.*' : 'localhost;127.*',
    AutoConfigURL: null
  };
}

function portAvailable(port) {
  return new Promise((resolve, reject) => {
    const server = net.createServer();
    server.once('error', () => reject(new Error(`端口 ${port} 已被占用，请修改端口或关闭占用程序`)));
    server.listen(port, '127.0.0.1', () => server.close(resolve));
  });
}
async function controller(port, secret, endpoint, signal = AbortSignal.timeout(1000)) {
  const res = await fetch(`http://127.0.0.1:${port}${endpoint}`, {
    headers: { Authorization: `Bearer ${secret}` }, redirect: 'error', signal
  });
  if (!res.ok) throw new Error('内核控制接口尚未就绪');
  return res.json();
}

async function waitForCore(probe, signal, budget = 8000, started) {
  const deadline = performance.now() + budget;
  const intervals = [35, 45, 60, 100];
  let attempt = 0;
  while (!signal.aborted && performance.now() < deadline) {
    const remaining = Math.max(1, Math.ceil(deadline - performance.now()));
    try {
      const result = await probe(AbortSignal.any([signal, AbortSignal.timeout(Math.min(remaining, 500))]));
      if (result?.version) return;
    } catch { /* The controller may still be binding its port. */ }
    const wait = Math.min(intervals[attempt++] ?? 180, deadline - performance.now());
    // Log output is only a wake-up hint. Only a successful authenticated
    // controller response is evidence of readiness.
    if (wait > 0) {
      try { await delay(wait, null, { signal: started ? AbortSignal.any([signal, started]) : signal }); }
      catch { signal.throwIfAborted(); started = null; }
    }
  }
  signal.throwIfAborted();
  throw new Error('内核启动超时，请查看日志');
}

async function terminate(proc) {
  if (!proc?.pid || proc.exitCode !== null || proc.signalCode != null) return;
  await new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      proc.off('exit', done);
      reject(new Error('内核未能及时停止，请稍后重试'));
    }, 4000);
    function done() { clearTimeout(timer); resolve(); }
    proc.once('exit', done);
    proc.kill();
  });
}

// Serialise cleanup with replacement and quit. A late exit can never clean up
// another generation's file, disconnect its session or restore its proxy.
function createCoreSession({
  win, dataPath, corePath, controllerPort, onStage, onReady, onStopped, log,
  launch = spawn, check = exec, probe = controller, available = portAvailable
}) {
  const recoveryFile = () => dataPath('proxy-recovery.json');
  let current, pending, serial = Promise.resolve(), generation = 0;
  function enqueue(job) {
    const result = serial.then(job);
    serial = result.catch(() => {});
    return result;
  }
  async function recoverProxy() {
    let backup;
    try { backup = JSON.parse(await fs.readFile(recoveryFile(), 'utf8')); }
    catch (e) { if (e.code === 'ENOENT') return; throw new Error('无法读取系统代理恢复记录'); }
    const restored = await win.restoreProxy(backup);
    await fs.unlink(recoveryFile());
    return restored;
  }
  async function applyProxy(target, previous) {
    const file = recoveryFile();
    await fs.writeFile(file + '.tmp', JSON.stringify({ values: previous, owned: target.ProxyServer }));
    await fs.rename(file + '.tmp', file);
    try { await win.setProxy(target, previous); }
    catch (error) {
      // A failed compare-and-set wrote nothing. Never restore over the external edit.
      if (error.code === 'PROXY_CHANGED') await fs.unlink(file);
      throw error;
    }
  }
  async function retire(restore) {
    const old = current;
    if (!old) {
      if (restore) await recoverProxy();
      return;
    }
    old.retiring = true;
    if (old.ready) {
      old.ready = false;
      onStopped();
    }
    try {
      await terminate(old.proc);
      current = null;
    } finally {
      try { if (restore) await recoverProxy(); }
      finally { await fs.rm(old.file, { force: true }); }
    }
  }
  function watch(record) {
    const { proc, abort } = record;
    let remainder = '';
    function onData(data) {
      if (current !== record || record.retiring) return;
      const lines = (remainder + data.toString().replace(/\x1b\[[0-9;]*m/g, '')).split(/\r?\n/);
      remainder = lines.pop().slice(-1200);
      for (const line of lines.filter(Boolean)) {
        if (!record.ready && /sing-box started/i.test(line)) record.started.abort();
        log(line.slice(0, 1200), /error|fatal/i.test(line) ? 'error' : 'info');
      }
    }
    proc.stdout.on('data', onData);
    proc.stderr.on('data', onData);
    function exited() {
      if (current !== record || record.retiring || abort.signal.aborted) return;
      abort.abort(new Error('代理内核已退出，请查看日志'));
      if (!record.ready) return; // start() owns its own rollback.
      record.ready = false;
      onStopped();
      log('内核意外退出，正在恢复系统代理', 'error');
      enqueue(async () => { if (current === record) await retire(true); })
        .catch(() => log('系统代理恢复失败，已保留恢复记录', 'error'));
    }
    proc.on('error', exited);
    proc.once('exit', exited);
  }
  function start({ config, settings, activeNode, replacing, startupProxy }) {
    const abort = new AbortController();
    pending = abort;
    return enqueue(async () => {
      const old = replacing ? current : null;
      const target = proxySettings(settings);
      const file = dataPath(`runtime-${process.pid}-core-${++generation}.json`);
      const secret = config.experimental.clash_api.secret;
      const { signal } = abort;
      let committed = false, switching = false, created = false;
      try {
        signal.throwIfAborted();
        onStage('check');
        if (replacing && (!old?.ready || old.abort.signal.aborted)) throw new Error('当前连接已结束');
        if (!replacing) await retire(true); // Retry any outstanding recovery before taking ownership.
        const handle = await fs.open(file, 'wx', 0o600);
        created = true;
        try { await handle.writeFile(JSON.stringify(config)); }
        finally { await handle.close(); }
        const samePort = old && old.port === settings.mixedPort;
        const validate = check(corePath(), ['check', '-c', file], { windowsHide: true, timeout: 15000, signal })
          .catch(() => { throw new Error('内核配置检查失败，请检查节点和分流规则'); });
        // Wait for all readers before deleting the staging file, including on failure.
        const results = await Promise.allSettled([
          validate, old ? win.proxyMatches(old.target) : (startupProxy ?? win.readProxy()),
          !samePort && available(settings.mixedPort), !old && available(controllerPort)
        ]);
        signal.throwIfAborted();
        const failure = results.find(r => r.status === 'rejected');
        if (failure) throw failure.reason;
        if (old && !results[1].value) throw new Error('系统代理已被其他程序修改，请先断开连接');
        if (old) old.abort.signal.throwIfAborted();
        const previous = old ? old.previous : results[1].value;
        switching = true;
        if (old) {
          await retire(false);
          if (!samePort && !await recoverProxy()) throw new Error('系统代理已变更，请重新连接');
          await Promise.all([available(controllerPort), available(settings.mixedPort)]);
        }
        signal.throwIfAborted();
        onStage('start');
        const proc = launch(corePath(), ['run', '-c', file], { windowsHide: true, stdio: ['ignore', 'pipe', 'pipe'] });
        const record = current = { proc, file, abort, secret, previous, target, port: settings.mixedPort, started: new AbortController() };
        watch(record);
        await waitForCore(timeout => probe(controllerPort, secret, '/version', timeout), signal, 8000, record.started.signal);
        function assertAlive() {
          signal.throwIfAborted();
          if (current !== record || proc.exitCode !== null || proc.signalCode != null) throw new Error('内核已停止');
        }
        assertAlive();
        if (!samePort || old.target.ProxyOverride !== target.ProxyOverride) {
          onStage('proxy');
          if (samePort) await win.setProxy(target, old.target);
          else await applyProxy(target, previous);
        } else if (!await win.proxyMatches(target)) {
          throw new Error('重连期间系统代理已被其他程序修改');
        }
        assertAlive();
        record.ready = true;
        onReady(config, activeNode);
        committed = true;
      } finally {
        if (pending === abort) pending = null;
        if (!committed) {
          try { if (switching) await retire(true); }
          finally { if (created) await fs.rm(file, { force: true }); }
        }
      }
    });
  }
  function cancel() { pending?.abort(new Error('已取消连接')); }
  function stop() { cancel(); return enqueue(() => retire(true)); }
  return { start, stop, cancel, recoverProxy: () => enqueue(recoverProxy),
    get active() { return current?.ready && !current.retiring && !current.abort.signal.aborted ? current : null; },
    stats: () => controller(controllerPort, current.secret, '/connections')
  };
}
module.exports = { createCoreSession, waitForCore, portAvailable };
