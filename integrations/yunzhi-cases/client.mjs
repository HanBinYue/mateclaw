import https from 'node:https'
import { checkServerIdentity } from 'node:tls'
import { createCipheriv, createDecipheriv, X509Certificate } from 'node:crypto'
import { readFileSync } from 'node:fs'

export function parseYunzhiJson(text) {
  return JSON.parse(text, (_key, value, source) => {
    if (typeof value === 'number' && Number.isInteger(value) && !Number.isSafeInteger(value)) {
      if (!source?.source) throw new Error('请使用 Node.js 22.12 或更新版本，以完整保留云智单号。')
      return source.source
    }
    return value
  })
}

function privateAgent(caFile, hostname) {
  if (!caFile) return new https.Agent({ keepAlive: true })
  const ca = readFileSync(caFile)
  const trusted = new X509Certificate(ca)
  return new https.Agent({
    keepAlive: true, ca: trusted.toString(), rejectUnauthorized: true,
    checkServerIdentity(host, peer) {
      // Some on-premise sites have a self-signed leaf without an IP SAN. Only
      // the exact certificate explicitly supplied for this configured host qualifies.
      if (host === hostname && peer.raw.equals(trusted.raw)) return undefined
      return checkServerIdentity(host, peer)
    },
  })
}

export function cloudLogin(env, legacy = {}) {
  // The two headers identify one login. A partial update must never mix two sessions.
  const source = Object.hasOwn(env, 'YUNZHI_TOKEN') || Object.hasOwn(env, 'YUNZHI_CLIENT_ID') ? env : legacy
  const token = String(source.YUNZHI_TOKEN ?? '').trim().replace(/^Bearer[ \t]+/i, '')
  const clientId = String(source.YUNZHI_CLIENT_ID ?? '').trim()
  if (!token || !clientId || /^Bearer$/i.test(token) || /[^\x21-\x7e]/.test(token + clientId)
      || token.includes('****') || clientId.includes('****')) {
    throw new Error('请在 yunzhi-cases 的环境变量中填写同一次云智登录的 YUNZHI_TOKEN 和 YUNZHI_CLIENT_ID。')
  }
  return { YUNZHI_TOKEN: token, YUNZHI_CLIENT_ID: clientId }
}

export function createClient(env, signal) {
  const base = new URL(env.YUNZHI_BASE_URL)
  if (base.protocol !== 'https:' || base.username || base.password || base.hash || base.search) {
    throw new Error('云智地址须为 HTTPS 站点和网关路径。')
  }
  const { YUNZHI_TOKEN: token, YUNZHI_CLIENT_ID: clientId } = cloudLogin(env)
  const agent = privateAgent(env.YUNZHI_CA_FILE, base.hostname)
  function crypt(text, decrypt) {
    const key = Buffer.from(env.YUNZHI_DICT_KEY || '', 'utf8')
    if (![16, 24, 32].includes(key.length)) throw new Error('未配置有效的云智低代码表单密钥。')
    const alg = 'aes-' + key.length * 8 + '-cbc'
    const codec = (decrypt ? createDecipheriv : createCipheriv)(alg, key, key.subarray(0, 16))
    return Buffer.concat([codec.update(text, decrypt ? 'base64' : 'utf8'), codec.final()]).toString(decrypt ? 'utf8' : 'base64')
  }
  async function request(method, path, { query = {}, body } = {}) {
    if (!/^\/(online|system)\//.test(path) || /[?#\\]/.test(path) || /(?:^|\/)\.\.(?:\/|$)/.test(decodeURIComponent(path))) {
      throw new Error('无效的云智业务接口。')
    }
    const target = new URL(base.href)
    target.pathname = base.pathname.replace(/\/$/, '') + path
    for (const [key, value] of Object.entries(query)) {
      if (value != null) target.searchParams.set(key, String(value))
    }
    const payload = body === undefined ? undefined : JSON.stringify(body)
    return new Promise((resolve, reject) => {
      const req = https.request(target, { method, agent,
        signal: signal ? AbortSignal.any([signal, AbortSignal.timeout(20000)]) : AbortSignal.timeout(20000),
        headers: { Authorization: 'Bearer ' + token, clientid: clientId, Accept: 'application/json',
          ...(payload === undefined ? {} : { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(payload) }) },
      }, res => {
        const chunks = []
        let length = 0
        res.on('data', chunk => {
          length += chunk.length
          if (length > 8 * 1024 * 1024) res.destroy(new Error('响应过大，请缩小分页范围。'))
          else chunks.push(chunk)
        })
        res.on('error', () => reject(new Error('接收云智响应时中断。')))
        res.on('end', () => {
          try {
            let value
            if (res.statusCode === 200) {
              try {
                value = parseYunzhiJson(Buffer.concat(chunks).toString('utf8'))
                // LowDesign's GET wrapper unwraps an encrypted response before reading res.data.
                if (method === 'GET' && typeof value === 'string') value = parseYunzhiJson(crypt(value, true))
              }
              catch { throw new Error('云智返回了非预期响应，请核对网关前缀、会话和接口格式。') }
            }
            const code = Number(res.statusCode === 200 ? value?.code : res.statusCode)
            if (code === 401) throw new Error('云智登录已失效或 clientid 不匹配，请更新 yunzhi-cases 的 YUNZHI_TOKEN 和 YUNZHI_CLIENT_ID 环境变量。')
            if (code === 403) throw new Error('当前云智账号没有该接口的权限。')
            if (res.statusCode !== 200 || ![0,200].includes(code) || value?.code == null) {
              throw new Error('云智接口 ' + path.split('/').slice(-2).join('/') + ' 未成功，状态码 ' + (Number.isFinite(code) ? code : '未知') + '。')
            }
            resolve(value.data)
          } catch (error) { reject(error) }
        })
      })
      req.on('error', error => reject(new Error(/CERT|SELF_SIGNED|VERIFY_LEAF|ISSUER/.test(error.code || '')
        ? '云智 HTTPS 证书未通过验证，请在本机指定经确认的站点公有证书。'
        : '云智网络请求未完成，请核对站点和网络。')))
      req.end(payload)
    })
  }
  return { request, encrypt: text => crypt(text,false), decrypt: text => crypt(text,true),
    encodeDictLabels: values => crypt(JSON.stringify(values),false), close: () => agent.destroy() }
}
