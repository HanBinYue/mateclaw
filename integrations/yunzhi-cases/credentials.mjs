import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

// Load per-user DPAPI credentials once at server startup through a private pipe.
// Java owns the Node process directly, including its normal stdio lifecycle.
const script = fileURLToPath(new URL('./configure.py', import.meta.url));
const child = spawnSync(process.env.YUNZHI_PYTHON, ['-B', script, '--credential-pipe'], {
  input: 'yunzhi-cases-stdio\n', windowsHide: true, encoding: 'utf8', timeout: 10_000,
});
if (child.status !== 0) throw new Error('云智凭据无法解密，请用启动 MateClaw 的同一 Windows 用户运行 configure.py。');
Object.assign(process.env, JSON.parse(child.stdout));
