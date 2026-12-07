import { pathToFileURL } from 'node:url'
import { Server } from '@modelcontextprotocol/sdk/server/index.js'
import { StdioServerTransport } from '@modelcontextprotocol/sdk/server/stdio.js'
import { CallToolRequestSchema, ListToolsRequestSchema } from '@modelcontextprotocol/sdk/types.js'
import { reportTools, readReport } from './reports.mjs'

const date = { type: 'string', format: 'date', pattern: '^\\d{4}-\\d{2}-\\d{2}$' }
const minute = { type: 'string', pattern: '^\\d{4}-\\d{2}-\\d{2}T(?:[01]\\d|2[0-3]):[0-5]\\d$' }
const period = { type: 'string', enum: ['AM', 'PM'] }
const reason = { type: 'string', minLength: 1, maxLength: 500 }
const confirmationMessage = '确认提交'
const approveMessage = '确认审批'
const approvalPageSize = 30
const expiryFormat = new Intl.DateTimeFormat('zh-CN', {
  timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit',
  hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23',
})
const recordFields = ['id', 'applicantName', 'approverName', 'status', 'comment', 'createdAt', 'decidedAt']
const cases = {
  leave: {
    title: '年假', recordTitle: '假单', idPattern: '^[0-9A-DF][0-9A-F]{11}$',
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
const approvals = {
  title: '审批', recordTitle: '审批待办', idPattern: '^E[0-9A-F]{11}$',
  fields: {
    kind: { type: 'string', enum: Object.keys(cases), description: '待办返回的事项类型' },
    id: { type: 'integer', minimum: 1, description: '该事项的业务单号' },
    approve: { type: 'boolean', description: '按主管明确指示，同意为 true，驳回为 false' },
    comment: { type: 'string', minLength: 0, maxLength: 500, description: '主管本人的意见。未提供时填空字符串' },
  },
  help: '请明确事项类型、单号和同意或驳回；有审批意见时保留主管原话。',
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
  if (spec === approvals) return '审批结果暂不能确认，请核对若依中的单据状态和意见后再处理。'
  return `暂时无法确认提交结果。请先查询本人的${spec.recordTitle}核实状态。`
}

function upstreamFailure(code, tool, message) {
  const { spec, action } = tool
  if (code === 401) return failure('若依未接受本次人事会话的身份凭证，请从已登录的 MateClaw 网页或本人的钉钉单聊办理。')
  if (spec === approvals && code === 403) return failure('若依未授权本次审批操作，请核对当前账号的人事绑定、审批权限及单据归属。')
  if (spec === approvals && [404, 409].includes(code)) return failure('该单据不在当前主管的可处理待办中，或已被处理。请核对单号和最新状态。')
  if (code === 403 && action === 'confirm') return failure('若依未授权提交。请核对本人账号的人事绑定与权限，重新查看草稿后，在同一对话中回复“确认提交”。')
  if (code === 403) return failure(`当前账号尚未绑定若依人事用户或缺少${spec.title}权限，请联系管理员。`)
  if (code === 410) return failure('草稿已失效或与本事项不符，请重新查看要办理的事项摘要。')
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
    if (schema.type === 'boolean') return typeof value === 'boolean'
    if (schema.type === 'integer') return Number.isSafeInteger(value) && value >= schema.minimum
    if (schema.type === 'number') return Number.isFinite(value) && value > 0 && /^\d+(?:\.\d{1,2})?$/.test(String(value))
    return typeof value === 'string' && (schema.minLength === 0 || value.trim().length > 0) && (!schema.maxLength || value.length <= schema.maxLength)
      && (!schema.enum || schema.enum.includes(value)) && (!schema.pattern || new RegExp(schema.pattern).test(value))
  })
}

function reviewOf(review) {
  if (typeof review?.passed !== 'boolean' || !Array.isArray(review.checks) || !review.checks.length
      || !review.checks.every(c => typeof c?.code === 'string' && typeof c.passed === 'boolean' && typeof c.detail === 'string')
      || review.passed !== review.checks.every(c => c.passed)) return null
  if (review.passed && (!review.policyTitle || !review.policyVersion)) return null
  const checks = review.checks.map(check => {
    const result = fieldsOf(check, ['code', 'passed', 'detail'])
    const ref = check.policyReference
    if (!check.passed && ref && ['title', 'version', 'article', 'quote'].every(key =>
      typeof ref[key] === 'string' && ref[key].trim())
      && ref.title === review.policyTitle && ref.version === review.policyVersion
      && typeof review.policyText === 'string' && review.policyText.includes(ref.quote)) {
      result.policyReference = fieldsOf(ref, ['title', 'version', 'article', 'quote'])
    }
    return result
  })
  return { ...fieldsOf(review, reviewFields), checks }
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

// Keep multiline reasons and bidirectional control characters inside a single value.
function displayValue(value) {
  return String(value).replace(/[\p{Cc}\p{Cf}\p{Zl}\p{Zp}]/gu, c =>
    '\\u' + c.codePointAt(0).toString(16).padStart(4, '0'))
}

function failedReviewMessage(review) {
  if (review.passed || !review.checks.some(c => c.policyReference)) return undefined
  const lines = review.checks.map(check => {
    const ref = check.policyReference
    const source = ref ? `（依据《${displayValue(ref.title)}》${displayValue(ref.version)} ${displayValue(ref.article)}）` : ''
    return `${check.passed ? '通过' : '未通过'} · ${displayValue(check.detail)}${source}`
  })
  return ['报销初审未通过', ...lines, '请按未通过项修改后重新生成草稿。'].join('\n')
}

function businessDetails(spec, draft) {
  const lines = []
  if (spec === cases.leave) {
    const periods = { AM: '上午', PM: '下午' }
    lines.push(`请假时段：${draft.startDate} ${periods[draft.startPeriod]} 至 ${draft.endDate} ${periods[draft.endPeriod]}`,
      `天数：${draft.days} 天`)
  } else if (spec === cases.overtime) {
    lines.push(`实际加班：${draft.startAt.replace('T', ' ')} 至 ${draft.endAt.replace('T', ' ')}`,
      `时长：${draft.durationMinutes} 分钟`)
  } else if (spec === cases.trip) {
    lines.push(`出差日期：${draft.startDate} 至 ${draft.endDate}`, `目的地：${displayValue(draft.destination)}`)
  } else {
    const r = draft.review
    const scopes = { IN_PROVINCE: '省内', OUT_OF_PROVINCE: '省外' }
    lines.push(`出差单 #${draft.tripId}　${displayValue(draft.destination)}　${r.startDate} 至 ${r.endDate}`,
      `申报：${scopes[draft.claimedScope]}差旅补助 ${draft.amount} 元`,
      `核定：${displayValue(r.grade)}，驻地 ${displayValue(r.homeProvince)}，目的地 ${displayValue(r.destinationProvince)}，按${scopes[r.actualScope]}标准`,
      `上限：${r.days} 天 × ${r.dailyLimit} 元/天 = ${r.maxAmount} 元`,
      `初审通过，依据《${displayValue(r.policyTitle)}》${displayValue(r.policyVersion)}`,
      ...r.checks.map(check => '通过 · ' + displayValue(check.detail)))
  }
  if (draft.reason) lines.push('事由：' + displayValue(draft.reason))
  return lines
}

function preview(draft, lines, phrase) {
  lines.push('有效至：' + expiryFormat.format(Date.parse(draft.expiresAt)) + '（北京时间）',
    '请单独回复「' + phrase + '」')
  return { ref: draft.draftId, expiresAt: draft.expiresAt, text: lines.join('\n') }
}

function approvalRecord(kind, row) {
  const spec = Object.hasOwn(cases, kind) && cases[kind]
  if (!spec || !row || !Number.isSafeInteger(row.id) || row.id < 1
      || typeof row.applicantName !== 'string' || !row.applicantName.trim()
      || !validFields(row, spec.fields) || !spec.calculated.every(key => row[key] != null)) return null
  const record = recordOf(row, spec)
  return record && { kind, ...record }
}

function approvalResult(action, data, args) {
  if (action === 'records') {
    if (!Array.isArray(data)) return failure('若依返回的审批待办格式异常。')
    const records = data.map(row => approvalRecord(row?.kind, row))
    if (!records.every(record => record?.status === 'PENDING' && (!args.kind || record.kind === args.kind))) return failure('若依返回的审批待办格式异常。')
    const page = args.page ?? 1
    const totalPages = Math.ceil(records.length / approvalPageSize)
    const start = (page - 1) * approvalPageSize
    const pageRecords = records.slice(start, start + approvalPageSize)
    const pagination = totalPages > 1 || args.page !== undefined
      ? { page, pageSize: approvalPageSize, total: records.length, totalPages, nextPage: page < totalPages ? page + 1 : null }
      : undefined
    const result = success({ pagination, records: args.page === undefined ? records : pageRecords })
    if (pageRecords.length) {
      const items = pageRecords.map(({ kind, id, applicantName }) => ({
        target: { system: 'ruoyi', kind, id },
        label: (cases[kind].recordTitle + ' #' + id + ' · ' + displayValue(applicantName)).slice(0, 180),
        decisions: ['agree', 'refuse'], commentRequired: false, commentMaxLength: 500,
      }))
      result.structuredContent = { mateclawUi: { version: 1, blocks: [{ type: 'approval-tasks', data: { items } }] } }
    }
    return result
  }
  if (action === 'confirm') {
    const record = approvalRecord(data?.kind, data)
    return record && ['APPROVED', 'REJECTED'].includes(record.status) ? success({ record }) : failure(unknownOutcome(approvals))
  }
  const record = approvalRecord(data?.kind, data?.record)
  if (!record || record.status !== 'PENDING' || record.kind !== args.kind || record.id !== args.id
      || data.approve !== args.approve || typeof data.comment !== 'string' || data.comment.trim() !== args.comment.trim()
      || !new RegExp(approvals.idPattern).test(data.draftId) || !Number.isFinite(Date.parse(data.expiresAt))) {
    return failure('若依返回的审批草稿不完整或与所选待办不符，请重新核对。')
  }
  const { draftId, expiresAt, approve, comment } = data
  const draft = { draftId, expiresAt, record, approve, comment }
  const spec = cases[record.kind]
  const lines = [`${spec.recordTitle}审批草稿`, `申请人：${displayValue(record.applicantName)}　单号：#${record.id}`,
    ...businessDetails(spec, record), `审批决定：${approve ? '同意' : '驳回'}`, `审批意见：${displayValue(comment) || '（未填写）'}`]
  return success({ draft, confirmationPreview: preview(draft, lines, approveMessage), confirmationMessage: approveMessage })
}

function resultFor({ action, spec }, data, args) {
  if (spec === approvals) return approvalResult(action, data, args)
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
    return success({ submitted: false, review, nextStep, reviewMessage: failedReviewMessage(review) })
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
    if (!draft.review?.passed || !['startDate', 'endDate', 'grade', 'homeProvince', 'destinationProvince',
      'days', 'dailyLimit', 'maxAmount'].every(k => draft.review[k] != null)
      || !spec.fields.claimedScope.enum.includes(draft.review.actualScope)) {
      return failure('报销初审清单缺失或未通过，请重新核对申报资料。')
    }
  }
  return success({ draft, confirmationPreview: preview(draft, [spec.title + '草稿', ...businessDetails(spec, draft)], confirmationMessage), confirmationMessage })
}

function buildTools() {
  const tools = new Map()
  for (const [kind, spec] of Object.entries({ ...cases, approval: approvals })) {
    const rejectedReview = kind === 'reimbursement' ? '初审退回时，如有 reviewMessage，向本人原样展示其中的检查结果和逐项制度引用。' : ''
    const definitions = spec === approvals ? [
      ['records', 'my_pending_approvals', '从钉钉单聊或 MateClaw 网页查询当前主管的审批待办，可按 kind 筛选。每页最多 30 张操作卡。有下一页时告诉用户当前页、总页数，可继续查看。请求下一页时保留原筛选并传 pagination.nextPage。', {
        kind: approvals.fields.kind, page: { type: 'integer', minimum: 1, description: '审批操作卡页码，从 1 开始。省略时返回全部文本记录及第一页操作卡。' },
      }],
      ['prepare', 'prepare_approval_decision', '选择一张分配给当前主管的待办，预览同意或驳回决定。完整展示 confirmationPreview.text 后等待本人确认审批。', spec.fields],
      ['confirm', 'confirm_approval_decision', '仅在主管单独回复“确认审批”后确认刚展示的一张单据。无需参数。', {}],
    ] : [
      ['records', `my_${kind}_records`, `查询当前登录人本人的${spec.recordTitle}及审批状态。无需参数。`, {}],
      ['prepare', `prepare_${kind}_request`, `为本人生成${spec.title}草稿。${spec.help}${rejectedReview}成功生成草稿时完整展示 confirmationPreview.text，等待本人另发“确认提交”。`, spec.fields],
      ['confirm', `confirm_${kind}_request`, `本人单独回复“确认提交”后，提交已核对的${spec.title}草稿。无需参数。${rejectedReview}`, { draftId: { type: 'string', pattern: spec.idPattern, description: '可省略。兼容已出具的带编号确认指令。' } }],
    ]
    for (const [action, name, description, fields] of definitions) {
      const readOnly = action === 'records'
      tools.set(name, { kind, spec, action, fields, descriptor: {
        name, description, inputSchema: { type: 'object', properties: fields, required: action === 'prepare' ? Object.keys(fields) : [] },
        annotations: { readOnlyHint: readOnly, idempotentHint: action !== 'prepare', destructiveHint: spec === approvals && action === 'confirm' },
      } })
    }
  }
  return tools
}

export function createServer({ origin = 'http://127.0.0.1:18081', request = fetch } = {}) {
  const endpoint = originFor(origin)
  const tools = buildTools()
  const server = new Server({ name: 'demo-company-personal-leave', version: '1.3.0' }, { capabilities: { tools: {} } })
  server.setRequestHandler(ListToolsRequestSchema, () => ({ tools: [...Array.from(tools.values(), t => t.descriptor), ...reportTools] }))
  server.setRequestHandler(CallToolRequestSchema, async ({ params }, { signal }) => {
    if (reportTools.some(tool => tool.name === params.name)) {
      return readReport(params.name, params.arguments ?? {}, endpoint, request, signal)
    }
    const tool = tools.get(params.name)
    if (!tool) return failure('未知的工具。')
    const { kind, spec, action, fields } = tool
    const phrase = spec === approvals ? approveMessage : confirmationMessage
    const { __mateclaw_token__: proof, ...args } = params.arguments ?? {}
    const extraArgs = Object.keys(args).some(k => !Object.hasOwn(fields, k))
    const invalidFields = action === 'prepare' ? !validFields(args, fields)
      : action === 'records' && !validFields(args, fieldsOf(fields, Object.keys(args)))
    if (extraArgs || invalidFields) {
      if (action === 'records' && spec === approvals) return failure('请按事项类型（年假、加班、出差或报销）或从 1 开始的整数页码查询待办。')
      if (action === 'records') return failure(`本人${spec.recordTitle}查询不接受其他参数。`)
      if (action === 'confirm') return failure(`确认时只需本人单独回复“${phrase}”。`)
      return failure(spec.help)
    }
    if (typeof proof !== 'string' || proof.length > 16384 || !/^[\w-]+\.[\w-]+\.[\w-]+$/.test(proof)) {
      return failure('缺少当前人事会话的身份凭证。请从已登录的 MateClaw 网页或本人的钉钉单聊办理。')
    }
    // This reference only selects the fixed endpoint path. RuoYi verifies the signed
    // proof and independently checks the exact reference, owner, draft and expiry.
    let ref
    if (action !== 'records') {
      try {
        ref = JSON.parse(Buffer.from(proof.split('.')[1], 'base64url').toString('utf8')).confirmed_action_ref
      } catch {
        return failure('本次人事会话的身份凭证无法读取，请重新办理。')
      }
      if (action === 'prepare' && ref != null) return failure('本条消息仅确认已展示的草稿。修改内容请另发消息。')
      if (action === 'confirm' && (typeof ref !== 'string' || !new RegExp(spec.idPattern).test(ref)
          || (Object.hasOwn(args, 'draftId') && args.draftId !== ref))) {
        return failure(`未取得此事项的本人确认，请重新查看该事项摘要后单独回复“${phrase}”。`)
      }
    }
    const paths = { records: spec === approvals ? 'pending' : 'mine', prepare: 'drafts', confirm: `drafts/${ref}/confirm` }
    const url = new URL(`${kind}/${paths[action]}`, endpoint)
    if (spec === approvals && action === 'records' && args.kind) url.searchParams.set('kind', args.kind)
    try {
      const headers = { Accept: 'application/json', 'X-MateClaw-Token': proof }
      if (action === 'prepare') headers['Content-Type'] = 'application/json'
      const response = await request(url, {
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
      return resultFor(tool, result.data, args)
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
