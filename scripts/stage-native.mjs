// electron-builder is only the NSIS frontend. Its --prepackaged input must be
// an exact allow-list, independent of any previous release/win-unpacked tree.
import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { createReadStream } from 'node:fs';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { rustToolchain } from './rust.mjs';

const root = fileURLToPath(new URL('../', import.meta.url));
export const stage = path.join(root, 'output', 'native-stage');
const core = path.join(root, 'resources', 'core');
const coreVersion = '1.12.14';
const coreFiles = ['sing-box.exe', 'LICENSE-sing-box', 'LICENSE-GPL-3.0.txt', 'LICENSE-source.txt', 'version.txt'];
const loader = 'WebView2Loader.dll';

export async function digest(file, algorithm = 'sha256') {
  const hash = createHash(algorithm);
  for await (const bytes of createReadStream(file)) hash.update(bytes);
  return hash.digest(algorithm === 'sha512' ? 'base64' : 'hex');
}

// Only the GNU toolchain dynamically links Microsoft's loader. Pick the exact
// locked crate's x64 DLL, never an arbitrary copy from PATH or another build.
async function findLoader(release, env) {
  const lock = await fs.readFile(path.join(root, 'src-tauri/Cargo.lock'), 'utf8');
  const version = /^name = "webview2-com-sys"\r?\nversion = "([^"]+)"/m.exec(lock)?.[1];
  if (!version) throw new Error('WebView2 dependency missing from Cargo.lock');
  const registry = path.join(env.CARGO_HOME || path.join(os.homedir(), '.cargo'), 'registry', 'src');
  const sources = await fs.readdir(registry).catch(() => []);
  const candidates = [path.join(release, loader), ...sources.map(dir =>
    path.join(registry, dir, `webview2-com-sys-${version}`, 'x64', loader))];
  for (const file of candidates) {
    const hash = await digest(file).catch(() => null);
    if (hash === '86545b66cdb0603bc26b626fb9ad610cb6e71f28d468f5ea66df23b03dda96d5') return file;
  }
  throw new Error('Missing or unverified x64 WebView2 loader for the GNU build');
}

export function checkExecutable(bytes, version) {
  const pe = bytes.length >= 64 ? bytes.readUInt32LE(60) : -1;
  if (pe < 64 || pe + 6 > bytes.length || bytes.toString('ascii', 0, 2) !== 'MZ' ||
      bytes.readUInt32LE(pe) !== 0x4550 || bytes.readUInt16LE(pe + 4) !== 0x8664) {
    throw new Error('Expected an x64 Windows native executable');
  }
  // Tauri's winres embeds the full semantic version as a UTF-16 string in
  // VS_VERSION_INFO. Windows aligns each String's value on a DWORD boundary.
  const key = Buffer.from('ProductVersion\0', 'utf16le');
  const value = Buffer.from(version + '\0', 'utf16le');
  let offset = bytes.indexOf(key);
  while (offset !== -1) {
    const start = Math.ceil((offset + key.length) / 4) * 4;
    if (bytes.subarray(start, start + value.length).equals(value)) return;
    offset = bytes.indexOf(key, offset + key.length);
  }
  throw new Error('Native executable version differs from package.json');
}

export async function nativeFiles() {
  const pkg = JSON.parse(await fs.readFile(path.join(root, 'package.json'), 'utf8'));
  const cargo = await fs.readFile(path.join(root, 'src-tauri/Cargo.toml'), 'utf8');
  if (/^version = "([^"]+)"/m.exec(cargo)?.[1] !== pkg.version) throw new Error('Cargo package version mismatch');
  const { rustc, env } = rustToolchain();
  const rust = env.CARGO_BUILD_TARGET || /^host: (.+)$/m.exec(
    execFileSync(rustc, ['-vV'], { env, encoding: 'utf8', windowsHide: true }))?.[1].trim();
  if (!/^x86_64-pc-windows-(gnu|msvc)$/.test(rust)) throw new Error('Unsupported Windows target');
  const release = path.resolve(root, env.CARGO_TARGET_DIR || 'src-tauri/target', env.CARGO_BUILD_TARGET || '', 'release');
  const app = path.join(release, 'supervpn.exe');
  checkExecutable(await fs.readFile(app), pkg.version);
  const files = new Map([['SuperVPN.exe', app]]);
  if (rust.endsWith('-gnu')) files.set(loader, await findLoader(release, env));
  const version = (await fs.readFile(path.join(core, 'version.txt'), 'utf8')).trim();
  const source = await fs.readFile(path.join(core, 'LICENSE-source.txt'), 'utf8');
  if (version !== coreVersion || !source.includes(`https://github.com/SagerNet/sing-box/archive/refs/tags/v${version}.tar.gz`)) {
    throw new Error('Core version and corresponding source must match the pinned release');
  }
  for (const file of coreFiles) files.set(`core/${file}`, path.join(core, file));
  return files;
}

async function checkDirectory(directory, files) {
  for (const prefix of ['', 'core/']) {
    const folder = path.join(directory, prefix);
    if (!(await fs.lstat(folder)).isDirectory()) throw new Error('Invalid native staging directory');
    for (const name of await fs.readdir(folder)) {
      if (!prefix && name === 'core') continue;
      const info = await fs.lstat(path.join(folder, name));
      if (!files.has(prefix + name) || !info.isFile() || info.nlink !== 1) {
        throw new Error('Unexpected file, directory or link in native staging area');
      }
    }
  }
}

export async function verifyStage(directory, files) {
  await checkDirectory(directory, files);
  for (const [name, source] of files) {
    const output = path.join(directory, name);
    if (!(await fs.stat(output)).size || await digest(output) !== await digest(source)) {
      throw new Error(`Missing or modified native file: ${name}`);
    }
  }
}

export async function prepareStage(directory, files) {
  // Preserve anything unrecognised, including user files and active clients.
  // Only overwrite the known individual build outputs, never delete a tree.
  for (const folder of [path.dirname(directory), directory, path.join(directory, 'core')]) {
    await fs.mkdir(folder, { recursive: true });
    if (!(await fs.lstat(folder)).isDirectory()) throw new Error('Invalid native staging directory');
  }
  await checkDirectory(directory, files);
  for (const [name, source] of files) await fs.copyFile(source, path.join(directory, name));
  await verifyStage(directory, files);
}

if (import.meta.main ?? (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href)) {
  const files = await nativeFiles();
  await prepareStage(stage, files);
  console.log(`Native stage verified (${files.size} files)`);
}
