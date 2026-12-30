import { spawn } from 'node:child_process';
import { statSync } from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';

const project = fileURLToPath(new URL('../', import.meta.url));
const isFile = file => statSync(file, { throwIfNoEntry: false })?.isFile();

// npm can supply both PATH and Path. Node passes only one spelling on Windows.
// Resolve absolute commands and pass a single search path to Cargo's children.
export function rustToolchain({ env = process.env, root = project, home = os.homedir() } = {}) {
  const child = { ...env };
  const directories = [];
  for (const key of Object.keys(child)) {
    if (key.toLowerCase() !== 'path') continue;
    directories.push(...child[key].split(path.delimiter).map(dir => dir.replace(/^"|"$/g, '')).filter(Boolean));
    delete child[key];
  }
  const cargoHome = env.CARGO_HOME || path.join(home, '.cargo');
  const userBin = path.resolve(cargoHome, 'bin');
  const search = [...directories, userBin];
  const find = name => search.map(dir => path.resolve(dir, name)).find(isFile);
  const cargo = find('cargo.exe');
  const rustc = find('rustc.exe');
  if (cargo && rustc) {
    child.PATH = [...new Set(search)].join(path.delimiter);
    return { cargo, rustc, env: child, portable: false };
  }

  const tools = path.join(root, 'output', 'tauri-tools');
  const bin = path.join(tools, 'rust', 'bin');
  const mingw = path.join(tools, 'mingw64', 'bin');
  if (!['cargo.exe', 'rustc.exe'].every(name => isFile(path.join(bin, name)))) {
    throw new Error('未找到完整的 Rust 工具链。请安装 Rust stable（含 Cargo 和 rustc），或按 README 配置项目本地工具链。');
  }
  if (!['gcc.exe', 'ar.exe', 'windres.exe'].every(name => isFile(path.join(mingw, name)))) {
    throw new Error('项目本地 Rust GNU 工具链缺少 MinGW-w64。请检查 output/tauri-tools/mingw64/bin。');
  }
  child.PATH = [bin, mingw, ...directories].join(path.delimiter);
  child.CARGO_HOME ||= path.join(tools, 'cargo');
  child.CARGO_TARGET_DIR ||= path.join(root, 'output', 'tauri-target');
  return { cargo: path.join(bin, 'cargo.exe'), rustc: path.join(bin, 'rustc.exe'), env: child, portable: true };
}

export function runCargo(toolchain, args) {
  return new Promise((resolve, reject) => {
    const child = spawn(toolchain.cargo, args, { env: toolchain.env, stdio: 'inherit', windowsHide: true });
    child.once('error', error => reject(new Error(`无法启动 Cargo（${error.code}），请检查 Rust 工具链和文件访问权限。`)));
    child.once('exit', code => resolve(code ?? 1));
  });
}

if (import.meta.main ?? (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href)) {
  try {
    process.exitCode = await runCargo(rustToolchain(), process.argv.slice(2));
  } catch (error) {
    console.error(error.message);
    process.exitCode = 1;
  }
}
