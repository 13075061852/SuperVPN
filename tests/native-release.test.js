import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import { gzipSync } from 'node:zlib';
import { checkExecutable, prepareStage, verifyStage } from '../scripts/stage-native.mjs';
import { checkFeed, verifyInstaller } from '../scripts/verify-release.mjs';

async function workspace(t) {
  const folder = await fs.mkdtemp(path.join(os.tmpdir(), 'supervpn-native-test-'));
  t.after(() => fs.rm(folder, { recursive: true, force: true }));
  return folder;
}

// Fixtures are deliberately inert byte buffers. No build, installer or process
// is run, and no path in the real output or release directory is opened.
test('native executable must include x64 PE and the exact product version', () => {
  const bytes = Buffer.alloc(256);
  bytes.write('MZ');
  bytes.writeUInt32LE(80, 60);
  bytes.write('PE\0\0', 80);
  bytes.writeUInt16LE(0x8664, 84);
  bytes.write('ProductVersion\0', 130, 'utf16le');
  bytes.write('1.2.3\0', 160, 'utf16le');
  checkExecutable(bytes, '1.2.3');
  assert.throws(() => checkExecutable(bytes, '1.2.30'), /version/);
  bytes.writeUInt16LE(0x14c, 84);
  assert.throws(() => checkExecutable(bytes, '1.2.3'), /x64/);
});

test('the NSIS stage excludes stale runtimes, user data and modified payloads', async t => {
  const dir = await workspace(t);
  const app = path.join(dir, 'mock-app'), core = path.join(dir, 'mock-core');
  await fs.writeFile(app, 'mock');
  await fs.writeFile(core, 'mock core');
  const files = new Map([['SuperVPN.exe', app], ['core/sing-box.exe', core]]);
  const dest = path.join(dir, 'stage');
  await prepareStage(dest, files);
  await prepareStage(dest, files);
  assert.deepEqual((await fs.readdir(dest)).sort(), ['SuperVPN.exe', 'core']);
  for (const extra of ['app.asar', 'electron.exe', 'core/state.bin']) {
    const pathName = path.join(dest, extra);
    await fs.writeFile(pathName, 'foreign');
    await assert.rejects(prepareStage(dest, files), /Unexpected/);
    assert.equal(await fs.readFile(pathName, 'utf8'), 'foreign');
    await fs.unlink(pathName);
  }
  await fs.writeFile(path.join(dest, 'core/sing-box.exe'), 'different');
  await assert.rejects(verifyStage(dest, files), /modified/);
});

test('public feed and native-only installer input are required', () => {
  const pkg = {
    scripts: { 'dist:ci': 'electron-builder --prepackaged output/native-stage --publish never' },
    build: {
      publish: [{ provider: 'github', owner: '13075061852', repo: 'SuperVPN' }],
      nsis: { packElevateHelper: false }
    }
  };
  assert.equal(checkFeed(pkg), '13075061852/SuperVPN');
  pkg.build.publish[0].private = true;
  assert.throws(() => checkFeed(pkg), /feed/);
  pkg.build.publish[0].private = false;
  pkg.scripts['dist:ci'] = 'electron-builder';
  assert.throws(() => checkFeed(pkg), /NSIS/);
});

test('update metadata and block map must describe exactly one installer', async t => {
  const dir = await workspace(t);
  const version = '1.2.3', url = 'SuperVPN-Setup-1.2.3.exe';
  const file = path.join(dir, url);
  const payload = Buffer.from('MZ fixture only');
  await fs.writeFile(file, payload);
  const sha512 = createHash('sha512').update(payload).digest('base64');
  const metadata = { version, path: url, sha512, files: [{ url, sha512, size: payload.length }] };
  const writeMeta = () => fs.writeFile(path.join(dir, 'latest.yml'), JSON.stringify(metadata));
  const writeMap = size => fs.writeFile(file + '.blockmap', gzipSync(JSON.stringify({
    version: '2', files: [{ offset: 0, checksums: ['mock'], sizes: [size] }]
  })));
  await writeMeta();
  await writeMap(payload.length);
  assert.equal((await verifyInstaller(dir, version)).sha512Verified, true);
  await assert.rejects(verifyInstaller(dir, '1.2.4'), /version/);
  await writeMap(payload.length + 1);
  await assert.rejects(verifyInstaller(dir, version), /blockmap/);
  metadata.files[0].url = 'unexpected.exe';
  await writeMeta();
  await assert.rejects(verifyInstaller(dir, version), /metadata/);
  await fs.appendFile(file, 'x');
  await assert.rejects(verifyInstaller(dir, version), /hash/);
});
