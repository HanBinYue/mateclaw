import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { cloudLogin } from './client.mjs';

// The vault supplies the pinned site and the MateClaw identity settings.
const script = fileURLToPath(new URL('./configure.py', import.meta.url));
const child = spawnSync(process.env.YUNZHI_PYTHON, ['-B', script, '--credential-pipe'], {
  input: 'yunzhi-cases-stdio\n', windowsHide: true, encoding: 'utf8', timeout: 10_000,
});
if (child.status !== 0) throw new Error('云智连接配置无法解密，请用启动 MateClaw 的同一 Windows 用户运行 configure.py。');
let local;
try { local = JSON.parse(child.stdout); }
catch { throw new Error('云智本机连接配置无法读取，请重新运行 configure.py。'); }
const login = cloudLogin(process.env, local);
Object.assign(process.env, local, login);
