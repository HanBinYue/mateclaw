import { pathToFileURL } from 'node:url'
import { Server } from '@modelcontextprotocol/sdk/server/index.js'
import { StdioServerTransport } from '@modelcontextprotocol/sdk/server/stdio.js'
import { CallToolRequestSchema, ListToolsRequestSchema } from '@modelcontextprotocol/sdk/types.js'

const toolName = 'my_leave_records'
const claimKey = '__mateclaw_token__'
const leavePath = '/company/integration/dingtalk/leave/mine'
const leaveFields = [
  'id', 'applicantName', 'approverName', 'startDate', 'startPeriod', 'endDate',
  'endPeriod', 'days', 'reason', 'status', 'comment', 'createdAt', 'decidedAt',
]

function leaveEndpoint(origin) {
  const url = new URL(origin)
  const localHttp = url.protocol === 'http:' && ['localhost', '127.0.0.1', '[::1]'].includes(url.hostname)
  if ((!localHttp && url.protocol !== 'https:') || url.username || url.password ||
      url.pathname !== '/' || url.search || url.hash) {
    throw new Error('Invalid demo-company origin')
  }
  return new URL(leavePath, url)
}

function failure(text) {
  return { isError: true, content: [{ type: 'text', text }] }
}

function upstreamFailure(code) {
  if (code === 401) return failure('若依未接受本次钉钉身份凭证，请管理员检查身份转发与验签配置。')
  if (code === 403) return failure('当前钉钉账号未绑定可查询假单的若依账号，或该账号无权查询。请管理员核对绑定与权限。')
  return failure('若依暂时无法返回本人假单，请稍后重试。')
}

export function createServer({ origin = 'http://127.0.0.1:18081', request = fetch } = {}) {
  const endpoint = leaveEndpoint(origin)
  const server = new Server({ name: 'demo-company-personal-leave', version: '1.0.0' }, { capabilities: { tools: {} } })

  server.setRequestHandler(ListToolsRequestSchema, () => ({
    tools: [{
      name: toolName,
      description: '查询当前钉钉发送人本人的年假申请及审批状态。无需提供员工姓名、工号或其他参数。',
      // The runtime adds its reserved claim after the model selects the tool.
      inputSchema: { type: 'object', properties: {} },
      annotations: { readOnlyHint: true, idempotentHint: true, destructiveHint: false },
    }],
  }))

  server.setRequestHandler(CallToolRequestSchema, async ({ params }, { signal }) => {
    if (params.name !== toolName) return failure('未知的工具。')
    const args = params.arguments ?? {}
    if (Object.keys(args).some(key => key !== claimKey)) return failure('本人假单查询不接受其他参数。')
    const proof = args[claimKey]
    if (typeof proof !== 'string' || proof.length > 16384 || !/^[\w-]+\.[\w-]+\.[\w-]+$/.test(proof)) {
      return failure('缺少有效的钉钉发送人凭证。请通过已配置身份转发的钉钉渠道查询。')
    }

    try {
      const response = await request(endpoint, {
        method: 'GET',
        headers: { Accept: 'application/json', 'X-MateClaw-Token': proof },
        redirect: 'error',
        signal: AbortSignal.any([signal, AbortSignal.timeout(10000)]),
      })
      if (!response.ok) {
        await response.body?.cancel()
        return upstreamFailure(response.status)
      }
      const result = await response.json()
      if (result?.code !== 200) return upstreamFailure(result?.code)
      if (!Array.isArray(result.data)) return failure('若依返回的假单数据格式异常。')
      const rows = result.data.map(row => {
        const record = {}
        for (const field of leaveFields) {
          if (Object.hasOwn(row, field)) record[field] = row[field]
        }
        return record
      })
      return { content: [{ type: 'text', text: JSON.stringify({ records: rows }) }] }
    } catch {
      return failure('读取本人假单失败，请检查若依连接后重试。')
    }
  })
  return server
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  try {
    await createServer({ origin: process.env.DEMO_COMPANY_ORIGIN }).connect(new StdioServerTransport())
  } catch {
    process.stderr.write('无法启动本人假单连接器，请检查 DEMO_COMPANY_ORIGIN 和 stdio 配置。\n')
    process.exitCode = 1
  }
}
