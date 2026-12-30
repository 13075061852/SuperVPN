const { execFile } = require('node:child_process');
const { promisify } = require('node:util');
const exec = promisify(execFile);
async function ps(script, input) {
  // Windows PowerShell otherwise uses the current console code page for redirected output.
  const prefix = "$ErrorActionPreference='Stop';[Console]::OutputEncoding=[Text.UTF8Encoding]::new($false);";
  try {
    const payload = input && Buffer.from(JSON.stringify(input)).toString('base64');
    const command = exec('powershell.exe', [
      '-NoProfile', '-NonInteractive', '-EncodedCommand', Buffer.from(prefix + script, 'utf16le').toString('base64'),
    ], { windowsHide: true, timeout: 15000 });
    if (payload) {
      // Proxy snapshots may contain credentials or exceed the Windows command-line limit.
      const stdin = command.child.stdin;
      stdin.on('error', () => {}); // An early process exit is reported by execFile.
      stdin.end(payload + '\n');
    }
    return (await command).stdout.trim();
  } catch {
    // Do not forward command lines, registry values, or PowerShell diagnostics to the UI.
    throw new Error('Windows 代理操作失败');
  }
}
async function readJson(script) {
  const text = await ps(script);
  try { return JSON.parse(text); }
  catch { throw new Error('无法读取 Windows 代理设置'); }
}
const environmentNotify = `Add-Type -TypeDefinition 'using System;using System.Runtime.InteropServices;public class EnvironmentRefresh{[DllImport("user32.dll",CharSet=CharSet.Unicode,SetLastError=true)]public static extern IntPtr SendMessageTimeout(IntPtr h,uint m,UIntPtr w,string l,uint f,uint t,out UIntPtr r);}';$result=[UIntPtr]::Zero;[EnvironmentRefresh]::SendMessageTimeout([IntPtr]0xffff,0x001a,[UIntPtr]::Zero,'Environment',2,500,[ref]$result)|Out-Null;`;
const adminQuery = '([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)';
const environmentQuery = `
function Read-ProxyEnvironment {
  $key=[Microsoft.Win32.Registry]::CurrentUser.OpenSubKey('Environment')
  try {
    $out=@{}
    foreach ($name in 'HTTP_PROXY','HTTPS_PROXY') {
      if ($null -ne $key -and $key.GetValueNames() -contains $name) {
        $kind=$key.GetValueKind($name).ToString()
        if ($kind -notin 'String','ExpandString') { throw 'Unsupported environment value type' }
        $out[$name]=@{exists=$true;value=$key.GetValue($name,$null,[Microsoft.Win32.RegistryValueOptions]::DoNotExpandEnvironmentNames);kind=$kind}
      } else { $out[$name]=@{exists=$false} }
    }
    return $out
  } finally { if ($key) { $key.Dispose() } }
}
`;
exports.readUserProxyEnvironment = () => readJson(environmentQuery + 'Read-ProxyEnvironment | ConvertTo-Json -Depth 4 -Compress');
exports.isAdmin = async () => (await ps(adminQuery)) === 'True';
exports.readStartupInfo = async () => {
  try {
    const info = await readJson(environmentQuery + proxyQuery + `
      $admin=${adminQuery}
      try { $environment=Read-ProxyEnvironment } catch { $environment=$null }
      try { $proxy=Get-CurrentProxy } catch { $proxy=$null }
      @{admin=$admin;environment=$environment;proxy=$proxy} | ConvertTo-Json -Depth 4 -Compress
    `);
    if (info?.proxy) checkSnapshot(info.proxy);
    return typeof info?.admin === 'boolean' ? info : null;
  } catch { return null; }
};
exports.writeUserProxyEnvironment = async values => {
  for (const name of ['HTTP_PROXY', 'HTTPS_PROXY']) {
    const item = values?.[name];
    if (!item || typeof item.exists !== 'boolean' || (item.exists && (typeof item.value !== 'string' || !['String', 'ExpandString'].includes(item.kind)))) throw new Error('无效的环境变量快照');
  }
  const encoded = Buffer.from(JSON.stringify(values)).toString('base64');
  await ps(`$values=[Text.Encoding]::UTF8.GetString([Convert]::FromBase64String('${encoded}'))|ConvertFrom-Json;$key=[Microsoft.Win32.Registry]::CurrentUser.CreateSubKey('Environment');try{foreach($name in @('HTTP_PROXY','HTTPS_PROXY')){$item=$values.$name;if($item.exists){$kind=[Microsoft.Win32.RegistryValueKind]([Enum]::Parse([Microsoft.Win32.RegistryValueKind],$item.kind));$key.SetValue($name,[string]$item.value,$kind)}else{$key.DeleteValue($name,$false)}};$key.Flush()}finally{$key.Dispose()};${environmentNotify}`);
};

const fields = ['ProxyServer', 'ProxyOverride', 'AutoConfigURL', 'ProxyEnable'];
function checkSnapshot(values) {
  if (!values || Object.keys(values).length !== fields.length || !fields.every(name =>
    Object.hasOwn(values, name) && (values[name] === null ||
      (name === 'ProxyEnable' ? [0, 1].includes(values[name]) : typeof values[name] === 'string')))) {
    throw new Error('无效的系统代理快照');
  }
  return values;
}

const proxyQuery = `
$path='Software\\Microsoft\\Windows\\CurrentVersion\\Internet Settings'
$fields=@('${fields.join("','")}')
function Read-Proxy {
  $snapshot=@{}
  foreach ($name in $fields) {
    $snapshot[$name]=$key.GetValue($name,$null,[Microsoft.Win32.RegistryValueOptions]::DoNotExpandEnvironmentNames)
  }
  return $snapshot
}
function Get-CurrentProxy {
  $key=[Microsoft.Win32.Registry]::CurrentUser.OpenSubKey($path)
  try { Read-Proxy } finally { if ($key) { $key.Dispose() } }
}
`;
exports.readProxy = async () => checkSnapshot(await readJson(proxyQuery + 'Get-CurrentProxy | ConvertTo-Json -Compress'));
exports.proxyMatches = async expected => {
  checkSnapshot(expected);
  const current = await exports.readProxy();
  return fields.every(name => current[name] === expected[name]);
};

const changeProxy = proxyQuery + `
function Test-Snapshot($actual, $expected) {
  foreach ($name in $fields) {
    if (-not [object]::Equals($actual.$name, $expected.$name)) { return $false }
  }
  return $true
}
function Set-Field($name, $value) {
  if ($null -eq $value) { $key.DeleteValue($name, $false) }
  elseif ($name -eq 'ProxyEnable') { $key.SetValue($name, $value, [Microsoft.Win32.RegistryValueKind]::DWord) }
  else { $key.SetValue($name, $value, [Microsoft.Win32.RegistryValueKind]::String) }
}
$request=[Text.Encoding]::UTF8.GetString([Convert]::FromBase64String([Console]::ReadLine())) | ConvertFrom-Json
foreach ($name in $fields) {
  if ($name -notin $request.values.PSObject.Properties.Name) { throw 'Incomplete snapshot' }
}
# An unrelated proxy must be skippable even if policy only allows read access.
$before=Get-CurrentProxy
if ($null -ne $request.owned -and (-not [object]::Equals($before.ProxyEnable,1) -or
    -not [object]::Equals($before.ProxyServer,$request.owned))) { return 'skipped' }
if ($null -ne $request.expected -and -not (Test-Snapshot $before $request.expected)) { return 'changed' }
if (Test-Snapshot $before $request.values) { return 'ok' }

Add-Type -TypeDefinition 'using System;using System.Runtime.InteropServices;public class InternetRefresh{[DllImport("wininet.dll")]public static extern bool InternetSetOption(IntPtr h,int o,IntPtr b,int l);}'
$key=[Microsoft.Win32.Registry]::CurrentUser.OpenSubKey($path,$true)
try {
  $pending=$before.Clone()
  $written=@()
  try {
    foreach ($name in $fields) {
      $value=$request.values.$name
      if ([object]::Equals($before.$name,$value)) { continue }
      if (-not (Test-Snapshot (Read-Proxy) $pending)) {
        if ($written.Count -eq 0) { return 'changed' }
        throw 'Proxy changed'
      }
      Set-Field $name $value
      $pending[$name]=$value
      $written+=$name
    }
    foreach ($option in 39,37) {
      [InternetRefresh]::InternetSetOption([IntPtr]::Zero,$option,[IntPtr]::Zero,0) | Out-Null
    }
    if (-not (Test-Snapshot (Read-Proxy) $request.values)) { throw 'Proxy verification failed' }
    return 'ok'
  } catch {
    # Undo partial writes only while no other program has changed our intermediate state.
    [array]::Reverse($written)
    foreach ($name in $written) {
      if (-not (Test-Snapshot (Read-Proxy) $pending)) { break }
      Set-Field $name $before.$name
      $pending[$name]=$before.$name
    }
    throw
  }
} finally { if ($key) { $key.Dispose() } }
`;

async function updateProxy(request) {
  const result = await ps(changeProxy, request);
  if (result === 'ok') return true;
  if (result === 'skipped' && request.owned) return false;
  if (result === 'changed') throw Object.assign(new Error('系统代理已由其他程序修改，未覆盖'), { code: 'PROXY_CHANGED' });
  throw new Error('系统代理设置未通过验证');
}
exports.setProxy = async (values, expected) => updateProxy({
  values: checkSnapshot(values),
  expected: expected === undefined ? undefined : checkSnapshot(expected),
});
exports.restoreProxy = async ({ owned, values } = {}) => {
  if (typeof owned !== 'string' || !owned) throw new Error('无效的系统代理备份');
  return updateProxy({ owned, values: checkSnapshot(values) });
};
