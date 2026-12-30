import { createServer } from 'vite';
import { runCargo, rustToolchain } from './rust.mjs';

// Own the development origin. Never expose native commands to another server
// which happened to bind our port first.
let vite;
try {
  const tools = rustToolchain();
  const args = ['run', '--locked', '--manifest-path', 'src-tauri/Cargo.toml', '--no-default-features'];
  // Run the same Vite + WebView2 entry with a temporary profile for the
  // startup smoke test. The QA feature blocks real connection operations.
  if (process.env.SUPERVPN_QA_BENCH === '1') args.push('--features', 'qa');
  vite = await createServer({ server: { host: '127.0.0.1', port: 5188, strictPort: true } });
  await vite.listen();
  if (tools.portable) console.log('已找到项目本地 Rust 工具链。');
  console.log('SuperVPN Dev 正在启动，首次编译可能需要几分钟。前端支持热更新。');
  // Keep the development origin bound until the application is done.
  process.on('SIGINT', () => console.log('请从托盘退出开发版，等待代理恢复。'));
  process.exitCode = await runCargo(tools, args);
} catch (error) {
  console.error('SuperVPN Dev 启动失败。' + error.message);
  process.exitCode = 1;
} finally {
  await vite?.close();
}
