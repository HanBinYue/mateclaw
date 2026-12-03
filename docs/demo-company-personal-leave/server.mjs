import { pathToFileURL } from 'node:url'
import { Server } from '@modelcontextprotocol/sdk/server/index.js'
import { StdioServerTransport } from '@modelcontextprotocol/sdk/server/stdio.js'
import { CallToolRequestSchema, ListToolsRequestSchema } from '@modelcontextprotocol/sdk/types.js'

const date = { type: 'string', format: 'date', pattern: '^\\d{4}-\\d{2}-\\d{2}$' }
const minute = { type: 'string', pattern: '^\\d{4}-\\d{2}-\\d{2}T(?:[01]\\d|2[0-3]):[0-5]\\d$' }
const period = { type: 'string', enum: ['AM', 'PM'] }
const reason = { type: 'string', minLength: 1, maxLength: 500 }
const recordFields = ['id', 'applicantName', 'approverName', 'status', 'comment', 'createdAt', 'decidedAt']
const cases = {
  leave: {
    title: '年假', recordTitle: '假单', idPattern: '^[0-9A-F]{12}$',
    fields: { startDate: date, startPeriod: period, endDate: date, endPeriod: period, reason },
    calculated: ['days'], help: '请填写起止日期（YYYY-MM-DD）、开始及结束时段（AM/PM）和请假事由。',
  },
  overtime: {
    title: '加班登记', recordTitle: '加班登记', idPattern: '^B[0-9A-F]{11}$',
    fields: { startAt: minute, endAt: minute, reason },
    calculated: ['durationMinutes'], help: '请填写已经完成的加班起止时间（YYYY-MM-DDTHH:mm，按当地时间）和事由。',
  },
  trip: {
    title: '出差申请', recordTitle: '出差单', idPattern: '^C[0-9A-F]{11}$',
    fields: { startDate: date, endDate: date, destination: { type: 'string', minLength: 1, maxLength: 120 }, reason },
    calculated: [], help: '请填写出发和返回日期（YYYY-MM-DD）、目的地和出差事由。',
  },
  reimbursement: {
    title: '报销登记', recordTitle: '报销单', idPattern: '^D[0-9A-F]{11}$',
    fields: {
      tripId: { type: 'integer', minimum: 1 },
      claimedScope: { type: 'string', enum: ['IN_PROVINCE', 'OUT_OF_PROVINCE'], description: '员工申报类别，省内或省外' },
      amount: { type: 'number', exclusiveMinimum: 0, description: '本次出差申报的补助总额（元，最多两位小数）' },
    },
    calculated: ['destination'], help: '请提供本人已批准且已结束的出差单号、申报类别（省内或省外）和补助总金额（元）。',
  },
}
const businessMessages = new Set([
  '开始和结束日期须按先后顺序填写，跨年请分别申请', '结束时段须在开始时段当天或之后，且不能早于开始时段',
  '当前账号尚未配置年假额度', '请联系管理员配置有效审批人', '年假可用额度不足', '申请日期与已有假单重叠',
  '请填写已完成的加班时段，结束时间应晚于开始时间', '加班时段请按分钟填写', '该时段与已有加班登记重叠',
  '返回日期应为出发当日或之后', '日期超出支持范围', '当前账号尚未配置审批人', '该请求编号已用于其他内容',
  '确认编号属于其他事项，请核对草稿摘要',
])
const reviewFields = ['passed', 'tripId', 'startDate', 'endDate', 'destination', 'claimedScope', 'amount',
  'policyId', 'policyTitle', 'policyVersion', 'policyText', 'grade', 'homeProvince', 'destinationProvince',
  'actualScope', 'days', 'dailyLimit', 'maxAmount']

function originFor(origin) {
  const url = new URL(origin)
  const localHttp = url.protocol === 'http:' && ['localhost', '127.0.0.1', '[::1]'].includes(url.hostname)
  if ((!localHttp && url.protocol !== 'https:') || url.username || url.password ||
      url.pathname !== '/' || url.search || url.hash) {
    throw new Error('Invalid demo-company origin')
  }
  return new URL('/company/integration/dingtalk/', url)
}

function failure(text) {
  return { isError: true, content: [{ type: 'text', text }] }
}

function success(value) {
  return { content: [{ type: 'text', text: JSON.stringify(value) }] }
}

function unknownOutcome(spec) {
  return `暂时无法确认提交结果。请先查询本人的${spec.recordTitle}核实状态。`
}

function upstreamFailure(code, tool, message) {
  const { spec, action } = tool
  if (code === 401) return failure('若依未接受本次钉钉身份凭证，请管理员检查身份转发与验签配置。')
  if (code === 403 && action === 'confirm') return failure('若依未授权提交。请核对账号权限，并由本人在单聊中单独发送对应事项摘要中的完整确认指令。')
  if (code === 403) return failure(`当前钉钉账号尚未绑定或缺少${spec.title}权限，请联系管理员。`)
  if (code === 410) return failure('草稿已失效或与本事项不符，请核对确认指令和事项，必要时重新生成摘要。')
  if ((code === 400 || code === 409) && businessMessages.has(message)) return failure(message)
  if (code === 400) return failure(spec.help)
  if (code === 409) return failure(`若依未能完成${spec.title}，请核对业务条件、审批人和已有单据。`)
  if (action === 'confirm') return failure(unknownOutcome(spec))
  if (action === 'prepare') return failure(`暂时无法取得${spec.title}草稿，请稍后重试。`)
  return failure(`若依暂时无法返回本人的${spec.recordTitle}，请稍后重试。`)
}

function fieldsOf(row, keys) {
  return Object.fromEntries(keys.filter(k => Object.hasOwn(row, k)).map(k => [k, row[k]]))
}

function validFields(args, fields) {
  return Object.entries(fields).every(([key, schema]) => {
    const value = args[key]
    if (schema.type === 'integer') return Number.isSafeInteger(value) && value >= schema.minimum
    if (schema.type === 'number') return Number.isFinite(value) && value > 0 && /^\d+(?:\.\d{1,2})?$/.test(String(value))
    return typeof value === 'string' && value.trim().length > 0 && (!schema.maxLength || value.length <= schema.maxLength)
      && (!schema.enum || schema.enum.includes(value)) && (!schema.pattern || new RegExp(schema.pattern).test(value))
  })
}

function reviewOf(review) {
  if (typeof review?.passed !== 'boolean' || !Array.isArray(review.checks) || !review.checks.length
      || !review.checks.every(c => typeof c?.code === 'string' && typeof c.passed === 'boolean' && typeof c.detail === 'string')
      || review.passed !== review.checks.every(c => c.passed)) return null
  if (review.passed && (!review.policyTitle || !review.policyVersion)) return null
  return { ...fieldsOf(review, reviewFields), checks: review.checks.map(c => fieldsOf(c, ['code', 'passed', 'detail'])) }
}

function recordOf(row, spec) {
  if (!row?.id || !row.status) return null
  const record = fieldsOf(row, [...recordFields, ...Object.keys(spec.fields), ...spec.calculated])
  if (spec === cases.reimbursement) {
    record.review = reviewOf(row.review)
    if (!record.review?.passed) return null
  }
  return record
}

function resultFor({ action, spec }, data) {
  if (action === 'records') {
    if (Array.isArray(data)) {
      const records = data.map(row => recordOf(row, spec))
      if (records.every(Boolean)) return success({ records })
    }
    return failure(`若依返回的${spec.recordTitle}数据格式异常。`)
  }
  const expense = spec === cases.reimbursement
  if (expense && ((action === 'prepare' && !data?.draftId) || (action === 'confirm' && data?.submitted === false))) {
    const review = reviewOf(data?.review)
    if (!review || (action === 'prepare' && review.passed)) return failure('未获得有效的报销初审草稿，请重新核对申报资料。')
    const nextStep = review.passed ? '资料或制度已变化，请重新生成草稿，并按新摘要确认。'
      : '初审未通过。请按检查明细修改后重新生成草稿。'
    return success({ submitted: false, review, nextStep })
  }
  if (action === 'confirm') {
    const record = recordOf(expense ? (data?.submitted === true && data.record) : data, spec)
    return record ? success({ record }) : failure(unknownOutcome(spec))
  }
  if (!data || typeof data.draftId !== 'string' || !new RegExp(spec.idPattern).test(data.draftId)
      || !validFields(data, spec.fields) || !spec.calculated.every(key => data[key] != null)
      || (spec.calculated.includes('days') && !(data.days > 0))
      || (spec.calculated.includes('durationMinutes') && !(data.durationMinutes > 0))
      || typeof data.expiresAt !== 'string' || !Number.isFinite(Date.parse(data.expiresAt))) {
    return failure('若依返回的草稿摘要不完整，请重新生成摘要。')
  }
  const draft = fieldsOf(data, ['draftId', ...Object.keys(spec.fields), ...spec.calculated, 'expiresAt'])
  if (expense) {
    draft.review = reviewOf(data.review)
    if (!draft.review?.passed) return failure('报销初审清单缺失或未通过，请重新核对申报资料。')
  }
  return success({ draft, confirmationMessage: `确认提交 ${data.draftId}` })
}

function buildTools() {
  const tools = new Map()
  for (const [kind, spec] of Object.entries(cases)) {
    const extras = kind === 'reimbursement' ? '展示初审清单中的每项结论、制度及其版本；未获得确认口令时请先核对原因。' : ''
    for (const [action, name, description, fields] of [
      ['records', `my_${kind}_records`, `查询当前钉钉发送人本人的${spec.recordTitle}及审批状态。无需参数。`, {}],
      ['prepare', `prepare_${kind}_request`, `为本人生成${spec.title}草稿。${spec.help}${extras}展示若依返回的摘要和确认指令并等待本人另发消息。`, spec.fields],
      ['confirm', `confirm_${kind}_request`, `提交本人已经单独发出完整确认指令的${spec.title}草稿。只接受该事项的草稿编号。`, { draftId: { type: 'string', pattern: spec.idPattern } }],
    ]) {
      const readOnly = action === 'records'
      tools.set(name, { kind, spec, action, fields, descriptor: {
        name, description, inputSchema: { type: 'object', properties: fields, required: Object.keys(fields) },
        annotations: { readOnlyHint: readOnly, idempotentHint: action !== 'prepare', destructiveHint: false },
      } })
    }
  }
  return tools
}

export function createServer({ origin = 'http://127.0.0.1:18081', request = fetch } = {}) {
  const endpoint = originFor(origin)
  const tools = buildTools()
  const server = new Server({ name: 'demo-company-personal-leave', version: '1.0.0' }, { capabilities: { tools: {} } })
  server.setRequestHandler(ListToolsRequestSchema, () => ({ tools: Array.from(tools.values(), t => t.descriptor) }))
  server.setRequestHandler(CallToolRequestSchema, async ({ params }, { signal }) => {
    const tool = tools.get(params.name)
    if (!tool) return failure('未知的工具。')
    const { kind, spec, action, fields } = tool
    const { __mateclaw_token__: proof, ...args } = params.arguments ?? {}
    if (Object.keys(args).some(k => !Object.hasOwn(fields, k)) || !validFields(args, fields)) {
      if (action === 'records') return failure(`本人${spec.recordTitle}查询不接受其他参数。`)
      if (action === 'confirm') return failure(`请使用${spec.title}摘要中的完整草稿编号。`)
      return failure(spec.help)
    }
    if (typeof proof !== 'string' || proof.length > 16384 || !/^[\w-]+\.[\w-]+\.[\w-]+$/.test(proof)) {
      return failure('缺少有效的钉钉发送人凭证。请通过已配置身份转发的钉钉渠道办理。')
    }
    const paths = { records: 'mine', prepare: 'drafts', confirm: `drafts/${args.draftId}/confirm` }
    try {
      const headers = { Accept: 'application/json', 'X-MateClaw-Token': proof }
      if (action === 'prepare') headers['Content-Type'] = 'application/json'
      const response = await request(new URL(`${kind}/${paths[action]}`, endpoint), {
        method: action === 'records' ? 'GET' : 'POST', headers,
        body: action === 'prepare' ? JSON.stringify(args) : undefined,
        redirect: 'error',
        signal: AbortSignal.any([signal, AbortSignal.timeout(10000)]),
      })
      if (!response.ok) {
        if (response.status === 400 || response.status === 409) {
          const result = await response.json().catch(() => null)
          return upstreamFailure(response.status, tool, result?.msg)
        }
        await response.body?.cancel()
        return upstreamFailure(response.status, tool)
      }
      const result = await response.json()
      if (result?.code !== 200) return upstreamFailure(result?.code, tool, result?.msg)
      return resultFor(tool, result.data)
    } catch {
      return upstreamFailure(503, tool)
    }
  })
  return server
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  try {
    await createServer({ origin: process.env.DEMO_COMPANY_ORIGIN }).connect(new StdioServerTransport())
  } catch {
    process.stderr.write('无法启动企业人事助理连接器，请检查 DEMO_COMPANY_ORIGIN 和 stdio 配置。\n')
    process.exitCode = 1
  }
}
