import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import { rustToolchain } from '../scripts/rust.mjs';

// All executable fixtures are empty. Only the path resolver is exercised here.
function fixture(t) {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'supervpn Rust 测试-'));
  t.after(() => fs.rmSync(root, { recursive: true, force: true }));
  const home = path.join(root, 'user');
  const tools = path.join(root, 'output', 'tauri-tools');
  const bin = path.join(tools, 'rust', 'bin');
  const gcc = path.join(tools, 'mingw64', 'bin');
  function files(dir, names = ['cargo.exe', 'rustc.exe']) {
    fs.mkdirSync(dir, { recursive: true });
    for (const name of names) fs.writeFileSync(path.join(dir, name), '');
  }
  return { root, home, bin, gcc, files, resolve: env => rustToolchain({ root, home, env }) };
}

test('a fresh PowerShell session uses the complete portable Rust installation and private cache', t => {
  const { root, bin, gcc, files, resolve } = fixture(t);
  files(bin);
  files(gcc, ['gcc.exe', 'ar.exe', 'windres.exe']);
  const env = Object.freeze({ Path: 'node_modules', PATH: 'system', OTHER: 'keep' });
  const tools = resolve(env);
  assert.equal(tools.cargo, path.join(bin, 'cargo.exe'));
  assert.equal(tools.rustc, path.join(bin, 'rustc.exe'));
  assert.equal(tools.portable, true);
  assert.deepEqual(tools.env.PATH.split(path.delimiter), [bin, gcc, 'node_modules', 'system']);
  assert.equal(tools.env.Path, undefined);
  assert.equal(tools.env.OTHER, env.OTHER);
  assert.equal(tools.env.CARGO_HOME, path.join(root, 'output', 'tauri-tools', 'cargo'));
  assert.equal(tools.env.CARGO_TARGET_DIR, path.join(root, 'output', 'tauri-target'));
});

test('existing PATH and user installations take precedence and retain custom Cargo paths', t => {
  const { root, home, bin, files, resolve } = fixture(t);
  const system = path.join(root, 'system');
  const user = path.join(home, '.cargo', 'bin');
  files(system);
  files(user);
  files(bin);
  const options = { Path: '"' + system + '"', CARGO_HOME: path.join(root, 'custom'), CARGO_TARGET_DIR: 'custom-target' };
  const tools = resolve(options);
  assert.equal(tools.cargo, path.join(system, 'cargo.exe'));
  assert.equal(tools.portable, false);
  assert.equal(tools.env.CARGO_HOME, options.CARGO_HOME);
  assert.equal(tools.env.CARGO_TARGET_DIR, options.CARGO_TARGET_DIR);
  assert.equal(resolve({}).rustc, path.join(user, 'rustc.exe'));
  files(path.join(options.CARGO_HOME, 'bin'));
  assert.equal(resolve({ CARGO_HOME: options.CARGO_HOME }).cargo, path.join(options.CARGO_HOME, 'bin', 'cargo.exe'));
});

test('missing Rust and incomplete MinGW fail before opening Vite with actionable messages', t => {
  const { bin, gcc, files, resolve } = fixture(t);
  assert.throws(() => resolve({}), /Cargo 和 rustc/);
  files(bin);
  files(gcc, ['gcc.exe', 'ar.exe']);
  assert.throws(() => resolve({}), /MinGW-w64/);
});
