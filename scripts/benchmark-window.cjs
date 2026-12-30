'use strict';
// Compare the local frontend in two isolated Windows processes. The legacy
// entry runs only with a fresh, empty profile, read-only IPC and no updater.
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { spawn } = require('node:child_process');
const root = path.resolve(__dirname, '..');

function electronBaseline() {
  const { app, ipcMain } = require('electron');
  const Module = require('node:module');
  if (app.isPackaged || !process.env.SUPERVPN_QA_BENCH) throw Error('Benchmarks require development mode');
  const dir = process.env.SUPERVPN_BENCH_TEMP;
  if (path.dirname(dir) !== path.resolve(os.tmpdir()) || !path.basename(dir).startsWith('svpn-bench-') || !fs.existsSync(path.join(dir, 'isolated-profile'))) throw Error('Benchmark needs a new profile');
  app.setPath('userData', dir);
  app.setPath('sessionData', dir);
  setTimeout(() => app.exit(1), 60000).unref();
  const preload = path.join(dir, 'preload.cjs');
  fs.writeFileSync(preload, fs.readFileSync(path.join(root, 'electron/preload.cjs'), 'utf8') +
    '\nwindow.__benchmarkReady = ts => ipcRenderer.send("benchmark-ready", ts);\n' +
    fs.readFileSync(path.join(root, 'src-tauri/qa-ready.js'), 'utf8'));
  ipcMain.once('benchmark-ready', (_, ts) => {
    console.log('QA_READY', ts);
    app.exit(0);
  });
  // Execute the pre-migration entry point, including the original Windows
  // startup read. Fail closed on any change to the isolation boundaries.
  const filename = path.join(root, 'electron/main.cjs');
  let code = fs.readFileSync(filename, 'utf8').replaceAll('\r\n', '\n');
  function replace(pattern, to) {
    const changed = code.replace(pattern, to);
    if (changed === code) throw Error('Legacy baseline changed. Verify isolation before rerunning.');
    code = changed;
  }
  replace(/if \(!app\.isPackaged\) \{\n  app\.setName\('SuperVPN Dev'\);[\s\S]+?\n\}/, '/* isolated profile */');
  replace("path.join(__dirname, 'preload.cjs')", JSON.stringify(preload));
  replace("if (app.isPackaged) window.loadFile(path.join(__dirname, '../dist/index.html'));\n  else window.loadURL('http://127.0.0.1:5188');", "window.loadFile(path.join(__dirname, '../dist/index.html'));");
  replace("app.getAppPath() + '/resources'", "path.join(__dirname, '../resources')");
  replace('return handle(method, payload);', "if (method === 'get') return view(); throw Error('read only');");
  replace('startupInfo, coreAvailable, core.recoverProxy(),', 'startupInfo, coreAvailable, undefined,');
  replace('if (info?.environment) {', 'if (false) {');
  replace("click: () => startupReady.then(() => handle('disconnect')).catch(e => log(errorText(e), 'error'))", "enabled: false");
  replace('app.quit(); } });\n  tray =', 'app.exit(1); } });\n  tray =');
  replace("app.on('before-quit', e => {", "app.on('before-quit', e => { app.exit(1); return;");
  const legacy = new Module(filename, module);
  legacy.filename = filename;
  legacy.paths = Module._nodeModulePaths(path.dirname(filename));
  legacy._compile(code, filename);
}

async function compare() {
  const qa = process.argv[2] && path.resolve(process.argv[2]);
  if (!qa || path.basename(qa) !== 'qa.exe' || !fs.existsSync(qa)) throw Error('Pass the copied --features qa binary named qa.exe');
  if (!fs.readFileSync(qa).includes(Buffer.from('SUPERVPN_QA_BENCH'))) throw Error('Refusing to launch a non-QA binary');
  const electron = require('electron');
  const order = ['electron', 'tauri'];
  const samples = { electron: [], tauri: [] };
  const reuse = process.argv.includes('--reuse');
  const profiles = new Map();
  function profile(name) {
    const dir = fs.mkdtempSync(path.join(path.resolve(os.tmpdir()), 'svpn-bench-'));
    fs.writeFileSync(path.join(dir, 'isolated-profile'), name);
    profiles.set(name, dir);
    return dir;
  }
  function cleanup() {
    for (const temp of profiles.values()) {
      if (path.dirname(temp) === path.resolve(os.tmpdir()) && path.basename(temp).startsWith('svpn-bench-')) {
        fs.rmSync(temp, { recursive: true, maxRetries: 12, retryDelay: 150 });
      }
    }
    profiles.clear();
  }
  async function measure(name) {
      const temp = profiles.get(name) || profile(name);
      const env = { ...process.env, SUPERVPN_QA_BENCH: '1', SUPERVPN_BENCH_TEMP: temp };
      const legacy = name === 'electron';
      const start = Date.now();
      const child = spawn(legacy ? electron : qa, legacy ? [__filename] : [], { cwd: root, windowsHide: true, env });
      let logs = '';
      child.stdout.on('data', b => { logs += b; });
      child.stderr.on('data', b => { if (process.env.QA_VERBOSE) process.stderr.write(b); });
      const code = await new Promise((resolve, reject) => {
        child.once('error', reject);
        child.once('exit', resolve);
      });
      const ts = Number(/QA_READY\s+(\d+)/.exec(logs)?.[1]);
      if (code || !(ts > start)) throw Error(name + ' benchmark did not finish');
      return ts - start;
  }
  const rounds = Math.min(30, Math.max(1, Number(process.env.SUPERVPN_BENCH_ROUNDS) || 7));
  try {
    for (let i = 0; i <= rounds; i++) {
      for (const name of order) {
        const ms = await measure(name);
        if (i) samples[name].push(ms);
        console.error(name, i || 'warmup', ms);
        await new Promise(r => setTimeout(r, 400));
        if (!reuse) cleanup();
      }
      order.reverse();
    }
  } finally { cleanup(); }
  const median = a => a.slice().sort((a, b) => a - b)[Math.floor(a.length / 2)];
  console.log(JSON.stringify({ reuse, samples, medianMs: { electron: median(samples.electron), tauri: median(samples.tauri) } }));
}
if (process.versions.electron) {
  try { electronBaseline(); } catch (e) { console.error(e.message); require('electron').app.exit(1); }
} else {
  compare().catch(e => { console.error(e.message); process.exitCode = 1; });
}
