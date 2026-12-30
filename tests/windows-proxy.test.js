import { test } from 'node:test';
import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { promisify } from 'node:util';
import vm from 'node:vm';

const source = readFileSync(new URL('../electron/windows.cjs', import.meta.url), 'utf8');
const require = createRequire(import.meta.url);
const owned = '127.0.0.1:17890';
const proxy = { ProxyEnable: 1, ProxyServer: owned, ProxyOverride: '<local>;localhost', AutoConfigURL: null };
const original = { ProxyEnable: 0, ProxyServer: null, ProxyOverride: '', AutoConfigURL: "https://example.test/汉字?x='a'" };
const onWindows = { skip: process.platform !== 'win32', timeout: 30000 };

function adapter(run) {
  function intercept() { throw new Error('Unexpected process call'); }
  intercept[promisify.custom] = (file, args) => {
    assert.equal(file, 'powershell.exe');
    const script = Buffer.from(args.at(-1), 'base64').toString('utf16le');
    let input;
    const command = Promise.resolve().then(() => run(script, input)).then(stdout => ({ stdout }));
    command.child = { stdin: { on() {}, end(line) { input = line; } } };
    return command;
  };
  const api = {};
  vm.runInNewContext(source, {
    exports: api, Buffer,
    require: name => name === 'node:child_process' ? { execFile: intercept } : require(name),
  });
  return api;
}

test('startup uses one query, handles process failure and does not expose command output', async () => {
  let calls = 0;
  const info = { admin: false, environment: { HTTP_PROXY: { exists: false }, HTTPS_PROXY: { exists: false } } };
  const win = adapter(() => { calls++; return JSON.stringify(info); });
  assert.deepEqual(structuredClone(await win.readStartupInfo()), info);
  assert.equal(calls, 1);
  for (const fail of [() => { throw Error('private-output'); }, () => 'private-output']) {
    const broken = adapter(fail);
    assert.equal(await broken.readStartupInfo(), null);
    for (const check of [broken.readProxy, () => broken.proxyMatches(proxy), () => broken.setProxy(proxy),
      () => broken.restoreProxy({ owned, values: original })]) {
      await assert.rejects(check, error => !String(error).includes('private-output'));
    }
  }
});

test('compare all four values exactly and reject invalid snapshots before starting a writer', async () => {
  const win = adapter(() => JSON.stringify(original));
  assert.equal(await win.proxyMatches(original), true);
  for (const change of [{ ProxyEnable: null }, { ProxyServer: '' }, { ProxyOverride: null },
    { AutoConfigURL: original.AutoConfigURL.toUpperCase() }]) {
    assert.equal(await win.proxyMatches({ ...original, ...change }), false);
  }
  let calls = 0;
  const invalid = adapter(() => { calls++; return 'ok'; });
  for (const values of [null, {}, { ...proxy, Unknown: 'abc' }, { ...proxy, ProxyEnable: '1' },
    { ...proxy, ProxyServer: 1234 }]) {
    await assert.rejects(() => invalid.setProxy(values), /无效/);
    await assert.rejects(() => invalid.setProxy(proxy, values), /无效/);
    await assert.rejects(() => invalid.restoreProxy({ owned, values }), /无效/);
  }
  assert.equal(calls, 0);
});

// Run the production PowerShell control flow with a memory-only key. Fail closed if
// the adapter ever introduces a new registry access or a native notification.
function memory(initial, { failAt = 0, externalEdit, kind = 'String' } = {}) {
  const events = [];
  let current = structuredClone(initial);
  const win = adapter(async (script, input) => {
    const isolated = script
      .replaceAll(/\[Microsoft\.Win32\.Registry\]::CurrentUser\.OpenSubKey\((?:\$path(?:,\$true)?|'Environment')\)/g, '$script:memoryKey')
      .replace(/^ *Add-Type .*InternetRefresh.*$/m, externalEdit === 'before' ? "$script:current.ProxyServer='external'" : '')
      .replace(/^ *\[InternetRefresh\]::InternetSetOption.*$/m, '$script:notifications+=$option' +
        (externalEdit === 'after' ? ";$script:current.ProxyServer='external'" : ''))
      .replace(/\(\[Security\.Principal\.WindowsPrincipal\].*Administrator\)/, '$true');
    assert.doesNotMatch(isolated, /HKCU|HKEY_|\[Microsoft\.Win32\.Registry\]|-ItemProperty|Add-Type|InternetSetOption|SendMessageTimeout/i);
    assert.ok(!isolated.includes(original.AutoConfigURL));
    const encoded = Buffer.from(JSON.stringify(current)).toString('base64');
    const stub = `
      $ErrorActionPreference='Stop'
      $script:current=[Text.Encoding]::UTF8.GetString([Convert]::FromBase64String('${encoded}')) | ConvertFrom-Json
      $script:writes=@()
      $script:notifications=@()
      $script:memoryKey=[pscustomobject]@{}
      $memoryKey | Add-Member ScriptMethod GetValue { param($name) $script:current.$name }
      $memoryKey | Add-Member ScriptMethod GetValueNames { $script:current.PSObject.Properties.Name }
      $memoryKey | Add-Member ScriptMethod GetValueKind { '${kind}' }
      $memoryKey | Add-Member ScriptMethod Dispose {}
      $memoryKey | Add-Member ScriptMethod SetValue {
        param($name,$value)
        $script:writes+=$name
        if ($script:writes.Count -eq ${failAt}) { throw 'private-output' }
        $script:current.$name=$value
      }
      $memoryKey | Add-Member ScriptMethod DeleteValue { param($name) $this.SetValue($name,$null) }
      try {
        $result=& {
          ${isolated}
        }
      } catch { $failure=$_.Exception.Message }
      @{current=$current;result=$result;failure=$failure;writes=$writes;notifications=$notifications} | ConvertTo-Json -Compress -Depth 6
    `;
    const command = promisify(execFile)('powershell.exe', [
      '-NoProfile', '-NonInteractive', '-EncodedCommand', Buffer.from(stub, 'utf16le').toString('base64'),
    ], { windowsHide: true, timeout: 10000 });
    command.child.stdin.end(input);
    const event = JSON.parse((await command).stdout);
    events.push(event);
    current = event.current;
    if (event.failure) throw new Error(event.failure);
    return event.result;
  });
  return { win, events, current: () => current };
}

test('startup preserves unexpanded user values and keeps admin when the user values are unreadable', onWindows, async () => {
  const values = { ...original, HTTP_PROXY: 'http://%HOST%:8888', HTTPS_PROXY: '' };
  const { win, events } = memory(values, { kind: 'ExpandString' });
  const startup = structuredClone(await win.readStartupInfo());
  assert.equal(events.length, 1);
  assert.equal(startup.admin, true);
  assert.deepEqual(startup.proxy, original);
  assert.deepEqual(startup.environment, structuredClone(await win.readUserProxyEnvironment()));
  assert.deepEqual(startup.environment.HTTP_PROXY, { exists: true, value: values.HTTP_PROXY, kind: 'ExpandString' });
  assert.deepEqual(startup.environment.HTTPS_PROXY, { exists: true, value: '', kind: 'ExpandString' });
  const unsupported = memory(values, { kind: 'DWord' });
  assert.deepEqual(structuredClone(await unsupported.win.readStartupInfo()), { admin: true, environment: null, proxy: original });
});

test('apply and restore each use one process, preserve empty strings and delete missing values', onWindows, async () => {
  const { win, events, current } = memory(original);
  assert.equal(await win.setProxy(proxy, original), true);
  assert.deepEqual(current(), proxy);
  assert.equal(await win.restoreProxy({ owned, values: original }), true);
  assert.deepEqual(current(), original);
  assert.equal(events.length, 2);
  for (const event of events) assert.deepEqual(event.notifications, [39, 37]);
  assert.equal(await win.proxyMatches(original), true);
  assert.deepEqual(events.at(-1).writes, []);
});

test('external changes block a conditioned write and skip restore for foreign or disabled proxies', onWindows, async () => {
  const { win, events, current } = memory(proxy);
  await assert.rejects(() => win.setProxy(original, { ...proxy, AutoConfigURL: '' }), /其他程序/);
  await assert.rejects(() => win.setProxy(original, { ...proxy, ProxyOverride: '<LOCAL>;localhost' }), /其他程序/);
  assert.equal(await win.restoreProxy({ owned: 'external', values: original }), false);
  assert.deepEqual(current(), proxy);
  const disabled = memory({ ...proxy, ProxyEnable: 0 });
  assert.equal(await disabled.win.restoreProxy({ owned, values: original }), false);
  const raced = memory(original, { externalEdit: 'before' });
  await assert.rejects(() => raced.win.setProxy(proxy, original), { code: 'PROXY_CHANGED' });
  assert.equal(raced.current().ProxyServer, 'external');
  for (const event of [...events, ...disabled.events, ...raced.events]) {
    assert.deepEqual(event.writes, []);
    assert.deepEqual(event.notifications, []);
  }
});

test('partial writes roll back, failed readback does not overwrite an intervening external change', onWindows, async () => {
  const partial = memory(original, { failAt: 3 });
  await assert.rejects(() => partial.win.setProxy(proxy), /Windows 代理操作失败/);
  assert.deepEqual(partial.current(), original);
  assert.equal(partial.events[0].writes.length, 5);
  const changed = memory(proxy, { externalEdit: 'after' });
  await assert.rejects(() => changed.win.restoreProxy({ owned, values: original }), /Windows 代理操作失败/);
  assert.equal(changed.current().ProxyServer, 'external');
  assert.equal(changed.events[0].failure, 'Proxy verification failed');
});
