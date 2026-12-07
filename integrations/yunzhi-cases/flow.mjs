import { randomUUID } from 'node:crypto'
import { isDeepStrictEqual } from 'node:util'
import { parseYunzhiJson } from './client.mjs'

const online = '/online/admin-api/online'
const workflow = online + '/flow'
const modelId = '2054735909982089217'
const definitionPrefix = 'JeeLowCode_' + modelId + ':'
const reserved = new Set(['id', 'tenant_id', 'create_dept', 'create_user', 'create_time', 'update_user',
  'update_time', 'is_deleted', 'pid', 'case_state', 'constructor', 'prototype', '__proto__'])
const modelRead = { readOnlyHint: true, idempotentHint: true }
const scalar = { type: ['string', 'number', 'boolean'] }
const stringId = { type: 'string', minLength: 1, maxLength: 128 }
const schema = (properties, required = []) => ({ type: 'object', properties, required, additionalProperties: false })

export const flowTools = [
  { name: 'case_form', description: '读取指定案件流程当前发布的发起表单、必填字段、选项及填写限制。', annotations: modelRead, inputSchema: schema({}) },
  { name: 'prepare_case_submission', description: '根据案件流程表单的真实字段和用户提供的事实创建填报预览。如返回缺少的必填字段，一次列全并请用户补充。', inputSchema: schema({
    fields: { type: 'object', additionalProperties: scalar, description: '键为 case_form 返回的字段编码，或唯一的字段中文名称。长编号、精确金额请使用字符串。' },
  }, ['fields']) },
  { name: 'my_case_tasks', description: '查询固定演示账号在指定案件流程的待办、已办或本人发起件。保留流程实例号与任务号。', annotations: modelRead, inputSchema: schema({
    scope: { type: 'string', enum: ['pending', 'done', 'applied'] },
    page: { type: 'integer', minimum: 1 }, processInstanceId: stringId,
  }) },
  { name: 'prepare_case_approval', description: '从本人待办中核实指定案件，预览一次同意或驳回。须从真实待办取得两个编号。', inputSchema: schema({
    taskId: stringId, processInstanceId: stringId, decision: { type: 'string', enum: ['agree', 'refuse'] },
    comment: { type: 'string', minLength: 1, maxLength: 1000, description: '用户指定或明确认可的审批意见' },
  }, ['taskId', 'processInstanceId', 'decision', 'comment']) },
]

function object(value, label) {
  if (typeof value === 'string') value = parseYunzhiJson(value)
  if (!value || typeof value !== 'object' || Array.isArray(value)) throw new Error(label + '格式无法识别。')
  return value
}
function id(value, label) {
  if (typeof value === 'number' && Number.isSafeInteger(value)) value = String(value)
  if (typeof value !== 'string' || !/^[0-9]{1,24}$/.test(value)) throw new Error(label + '无效。')
  return value
}
function workflowId(value) {
  if (typeof value !== 'string' || !/^[a-zA-Z0-9_:-]{1,128}$/.test(value)) throw new Error('请提供云智返回的完整流程或任务编号。')
  return value
}
function onlyKeys(args, keys) {
  if (Object.keys(args).some(key => !keys.includes(key))) throw new Error('收到未声明的输入字段。')
}
function mode(value) { return value && typeof value === 'object' ? value.add : value }
function truth(value) { return [true, 'Y', 'true', 1].includes(value) }
function safeText(value) { return JSON.stringify(String(value)).replace(/[\u007f\u202a-\u202e\u2066-\u2069]/gu, '') }
const post = (ctx, tail, body) => ctx.request('POST', workflow + tail, { body })

async function getModel(ctx) {
  const detail = await post(ctx, '/workspace/detail', { modelId })
  if (id(detail?.id, '云智模型编号') !== modelId || !detail.processDefinitionId?.startsWith(definitionPrefix)) {
    throw new Error('当前部署定义与指定案件模型不一致，请核对云智发布版本。')
  }
  return detail
}

async function loadForm(ctx) {
  const detail = await getModel(ctx)
  const root = object(detail.modelConfig, '流程节点')
  const formId = id(object(detail.formConfig, '节点表单').root || root.props?.startFormId, '发起表单编号')
  const design = await ctx.request('GET', online + '/desform/detail', { query: { desFormId: formId } })
  const form = object(design?.desformJson, '云智表单设计')
  const tableId = id(form.tableDesignId, '发起表单绑定的申报表编号')
  if (!truth(form.isSubmitTable)) throw new Error('云智发起表单未启用提交到绑定表。')
  // A form's submission table can also be exposed in a query menu.
  const config = await ctx.request('GET', online + '/dbform/get/web-config', { query: { dbformId: tableId } })
  if (config?.dbForm?.tableName !== 'cm_defendant_case_record') throw new Error('发起表单的绑定表与被告案件申报记录表不一致，无法安全填报。')
  if (!Array.isArray(config.fieldList)) throw new Error('云智未返回被告案件申报记录表的字段配置。')
  const reasons = []
  if (form.jsEnhance?.trim() && !/^\s*return\s*\{\s*\}\s*;?\s*$/.test(form.jsEnhance)) {
    reasons.push('发起表单配置了自定义网页逻辑，需在原页面核对后办理。')
  }
  if (root.children?.props?.assignType === 'root_assign') reasons.push('该流程要求发起人自选审批人，请在云智页面选择。')
  const formatter = String(root.props?.contentFormFormatting || '').replace(/\/\/[^\n]*/g, '').replace(/\s+/g, '')
  const summaryFields = root.props?.contentFieldList
  if (truth(root.props?.isCustomContent) && formatter && summaryFields?.length && summaryFields !== '[]' &&
      !/^return\{formatting\(formData\)\{returnformData;?\}\};?$/.test(formatter)) {
    reasons.push('该部署使用自定义流程摘要脚本，需按原页面办理。')
  }
  const fields = []
  const metadata = new Map(config.fieldList.map(item => [item.fieldCode, item]))
  const permissions = new Map((config.webConfigRoleFieldVoList || []).map(item => [item.fieldCode, item]))
  const columns = [form.column, ...(form.group || []).filter(g => mode(g.display) !== false).map(g => g.column)]
  for (const column of columns) {
    for (const [key, field] of Object.entries(column || {})) {
      const meta = metadata.get(key), perm = permissions.get(key)
      if (!meta || reserved.has(key) || !/^[a-zA-Z][a-zA-Z0-9_]*$/.test(key) ||
          perm?.enableState === 'N' || perm?.formIsView || perm?.formIsEdit ||
          mode(field.display) === false || mode(field.disabled) || mode(field.readonly) || field.addDisabled) continue
      const required = truth(mode(field.required)) || meta.webEntity?.isRequired === 'Y'
      fields.push({ key, label: String(field.label || meta.fieldName || key), type: field.type || 'input',
        required, field, meta })
    }
  }
  if (!fields.length) reasons.push('未读到可填案件字段。')
  if (config.subDbFormIdList?.length) reasons.push('申报表包含关联子表，请在云智页面填写。')
  return { name: detail.modelName, definition: detail.processDefinitionId, root, formId, tableId, fields, reasons }
}

function fieldInfo({ key, label, type, required, field }) {
  const result = { key, label, type, required }
  if (type === 'deptSelect') result.input = '云智选择器中唯一的部门全称或准确编号'
  if (type === 'ueditor') result.input = '案件情况的纯文字，可换行'
  if (['file','image','upload'].includes(type)) result.input = '已有附件须在云智页面上传，选填时可以省略'
  if (field.dicType === 'static') result.options = (field.staticDicData || []).map(({ label, value }) => ({ label, value }))
  return result
}

async function department(ctx, field, raw) {
  const scope = field.findType || 'all'
  if (!['all', 'sub', 'now'].includes(scope)) throw new Error('无法识别云智部门控件的可选范围。')
  const options = await ctx.request('GET', online + '/adapter/dept/list', {query: {type: scope}})
  if (!Array.isArray(options)) throw new Error('未读取到本账号的部门可选范围。')
  const disabled = new Set((Array.isArray(field.disabledIds) ? field.disabledIds : String(field.disabledIds || '').split(',')).map(String))
  const wanted = String(raw).trim()
  const found = options.filter(row => !row.disabled && !disabled.has(String(row.deptId)) &&
    (String(row.deptId) === wanted || row.deptName === wanted))
  if (found.length !== 1) throw new Error(found.length
    ? '部门名称重名，请提供云智选择器中对应的部门编号。' : '本账号的部门选择器中未找到该单位，请核对单位全称或部门编号。')
  return { value: id(found[0].deptId, '云智部门编号'), text: String(found[0].deptName) }
}

async function selection(ctx, item, raw) {
  const f = item.field
  let options
  if (f.dicType === 'static') options = f.staticDicData || []
  else if (f.dicType === 'code' && /^[\w.-]+$/.test(f.dicCode)) {
    const list = await ctx.request('GET', '/system/dict/data/type/' + encodeURIComponent(f.dicCode))
    options = list.map(row => ({ value: row.dictValue, label: row.dictLabel }))
  } else if (f.dicType === 'table' && /^\d+$/.test(f.dictTable) && [f.dictText, f.dictCode].every(k => /^[a-zA-Z][\w]*$/.test(k))) {
    const projection = ctx.encrypt(JSON.stringify({ dbformId: f.dictTable, fieldCodeList: [...new Set([f.dictCode, f.dictText])] }))
    const matches = new Map()
    for (const key of new Set([f.dictText, f.dictCode])) {
      const data = await ctx.request('POST', online + '/dbform-data/list/' + f.dictTable, {
        body: { [key]: raw, pageNo: 1, pageSize: 50, jeeLowCode_dictTableField: projection },
      })
      if (!Array.isArray(data?.records)) throw new Error(item.label + '关联选项无法读取。')
      if (Number(data.total) > data.records.length) throw new Error(item.label + '匹配范围过大，请填云智选项的唯一编号。')
      for (const row of data.records) {
        if (String(row[key]) === String(raw)) matches.set(String(row[f.dictCode]), { value: row[f.dictCode], label: row[f.dictText] })
      }
      if (matches.size) break
    }
    options = [...matches.values()]
  } else throw new Error(item.label + '使用自定义选项，请在云智原页面核对。')
  const hits = options.filter(option => String(option.value) === String(raw) || String(option.label) === String(raw))
  if (hits.length !== 1) throw new Error(item.label + '未唯一匹配，请提供该字段的准确选项。')
  return { value: String(hits[0].value), text: String(hits[0].label) }
}

async function bindValue(ctx, item, raw) {
  const f = item.field
  if (!['string','boolean','number'].includes(typeof raw) || !String(raw).trim() || String(raw).length > 6000) {
    throw new Error(item.label + '需要有效的文本或数值。')
  }
  if (['file','image','upload'].includes(item.type)) throw new Error(item.label + '需要文件上传，请在云智原页面办理；无需上传时可以省略该字段。')
  if (f.multiple || ['layoutTable','layoutTabs','customControl','userSelect'].includes(item.type)) {
    throw new Error(item.label + '需要云智原页面控件。')
  }
  if (item.type === 'deptSelect') return department(ctx, f, raw)
  if (item.type === 'ueditor') {
    const text = String(raw).trim().replace(/\r\n?/g,'\n')
    const value = text.split('\n').map(line => '<p>' + (line.replaceAll('&','&amp;').replaceAll('<','&lt;').replaceAll('>','&gt;') || '<br>') + '</p>').join('')
    return { value, text, previewOnlyText: true }
  }
  if (f.dicType || ['select','radio','tree','dicTableSelect','checkbox','cascader'].includes(item.type)) return selection(ctx, item, raw)
  const value = String(raw).trim()
  if (!['input','textarea','number','date','datetime','month','year','time'].includes(item.type)) throw new Error(item.label + '控件需要云智原页面办理。')
  if (item.type === 'number' || ['Integer','BigInt','BigDecimal','Double'].includes(item.meta.fieldType)) {
    if (!/^-?\d+(?:\.\d+)?$/.test(value) || (['Integer','BigInt'].includes(item.meta.fieldType) && value.includes('.'))) {
      throw new Error(item.label + '格式应为有效数值。')
    }
    if (f.min != null && Number(value) < Number(f.min) || f.max != null && Number(value) > Number(f.max)) throw new Error(item.label + '超出表单范围。')
  }
  if (['date','datetime'].includes(item.type)) {
    const match = /^(\d{4}-\d{2}-\d{2})(?: (?:[01]\d|2[0-3]):[0-5]\d:[0-5]\d)?$/.exec(value)
    if (!match || (item.type === 'date') !== (value.length === 10) || !Number.isFinite(Date.parse(match[1])) ||
        new Date(match[1]).toISOString().slice(0, 10) !== match[1]) throw new Error(item.label + '日期格式不正确。')
  }
  if (f.maxlength && value.length > Number(f.maxlength)) throw new Error(item.label + '超过最大长度。')
  return { value, text: value }
}

async function prepareSubmission(ctx, args) {
  onlyKeys(args, ['fields'])
  const supplied = object(args.fields, '填报字段')
  const form = await loadForm(ctx)
  if (form.reasons.length) throw new Error(form.reasons.join(' '))
  const canStart = await ctx.request('GET', workflow + '/bpm/model/mylist')
  if (!Object.values(canStart || {}).some(group => group?.modelList?.some(model => String(model.id) === modelId))) {
    throw new Error('当前云智账号未获准发起这个案件流程。')
  }
  if (!Object.values(supplied).some(value => value != null && String(value).trim())) {
    return { status: '待补充', fields: form.fields.map(fieldInfo), message: '请说明希望填报的案件资料，例如案号、涉案企业或受理机构。' }
  }
  const inputs = new Map()
  for (const [key, value] of Object.entries(supplied)) {
    const hits = form.fields.filter(f => f.key === key || f.label === key)
    if (hits.length !== 1 || inputs.has(hits[0].key)) throw new Error('存在重复或未开放的填报字段，请先读取案件表单。')
    inputs.set(hits[0].key, value)
  }
  const missing = [], lines = [], values = {}
  for (const item of form.fields) {
    const value = inputs.get(item.key) ?? item.field.value
    const emptyFile = ['file','image','upload'].includes(item.type) && (value === '[]' || (Array.isArray(value) && !value.length))
    if (value == null || value === '' || emptyFile) {
      if (item.required) missing.push(item.label)
      continue
    }
    const checks = item.field.verifyConfig ? parseYunzhiJson(item.field.verifyConfig) : []
    if (checks.some(r => r.display && r.type !== 'only') || item.field.rules?.some(r => !r.required)) throw new Error(item.label + '配置了额外表单校验，请在云智原页面核对。')
    const normalized = await bindValue(ctx, item, value)
    values[item.key] = normalized.value
    lines.push(item.label + '：' + safeText(normalized.text) + (normalized.value !== normalized.text && !normalized.previewOnlyText ? '（' + safeText(normalized.value) + '）' : ''))
  }
  if (missing.length || !lines.length) return { status: '待补充', required: missing, message: '请补充真实填报资料。' }
  const content = {}
  if (truth(form.root.props?.isCustomContent) && form.root.props?.contentFieldList) {
    const list = form.root.props.contentFieldList
    content.jeeBpm_contentList = (typeof list === 'string' ? parseYunzhiJson(list) : list).map(({fieldCode, fieldName, isRow}) =>
      ({ label: fieldName, value: values[fieldCode] ?? '', isRow }))
    content.jeeBpm_contentStr = content.jeeBpm_contentList.map(r => r.label + ':' + r.value).join(';')
  }
  return { previewText: ['发起云智案件流程：' + form.name, ...lines, '确认后将保存申报记录并发起流程。'].join('\n'),
    command: { args, definition: form.definition, formId: form.formId, tableId: form.tableId, values, content, lines } }
}

const lists = { pending: '/workspace/todo-list', done: '/workspace/done-list', applied: '/workspace/apply-list' }
async function taskPage(ctx, args) {
  onlyKeys(args, ['scope','page','processInstanceId'])
  const scope = args.scope ?? 'pending', page = args.page ?? 1
  if (!Object.hasOwn(lists, scope) || !Number.isSafeInteger(page) || page < 1) throw new Error('查询范围或页码无效。')
  const model = await getModel(ctx)
  const body = { processDefinitionName: model.modelName, pageNo: page, pageSize: 30 }
  if (!body.processDefinitionName) throw new Error('云智未返回流程名称。')
  if (args.processInstanceId) body.processInstanceId = workflowId(args.processInstanceId)
  const data = await post(ctx, lists[scope], body)
  if (!Array.isArray(data?.records)) throw new Error('云智流程列表格式异常。')
  const records = data.records.filter(t => String(t.processDefinitionId).startsWith(definitionPrefix) &&
    (!args.processInstanceId || String(t.processInstanceId) === args.processInstanceId))
  return { records, page, hasMore: Number(data.total) > page * body.pageSize }
}

function publicTask(t) {
  const form = t.applyFormDataMap || {}
  return { processInstanceId: t.processInstanceId, taskId: t.taskId, serialCode: t.serialCode,
    nodeName: t.nodeName, flowState: t.flowState, taskState: t.taskState,
    caseNumber: form.case_stage_no, court: form.court_or_arbitral, claimPrincipal: form.claim_amt_principal,
    applicant: t.startUserInfo?.userName, appliedAt: t.applyTime }
}

function availableDecisions(task) {
  if (typeof task.nodeId !== 'string' || !task.nodeId || task.nodeId === 'root' || task.nodeId.startsWith('root_')
      || truth(task.isRootAssign) || truth(task.moreApprovalFlag)) return []
  let props
  try { props = object(task.nodeProperties, '审批节点配置') } catch { return [] }
  if (truth(props.isSign) || ![undefined, null, '', 'default', 'custom'].includes(props.approveFormType)) return []
  const ordinaryForm = kind => props.approveFormType !== 'custom' || [null, undefined, '', 'default'].includes(kind)
  const decisions = []
  if (ordinaryForm(props.approvePassType)) decisions.push('agree')
  if (ordinaryForm(props.approveNoPassType) && truth(props.btnAuth?.noPass?.bool)) decisions.push('refuse')
  return decisions
}

function approvalItem(task) {
  const decisions = availableDecisions(task)
  if (!decisions.length) return null
  let target
  try {
    target = { system: 'yunzhi', taskId: workflowId(task.taskId), processInstanceId: workflowId(task.processInstanceId) }
  } catch { return null }
  const row = publicTask(task)
  const suffix = ' · 任务 ' + target.taskId
  const title = ['被告案件', row.caseNumber || row.serialCode, row.nodeName].filter(Boolean).join(' · ')
    .replace(/[\p{Cc}\p{Cf}\p{Zl}\p{Zp}]/gu, ' ')
  return { target, label: title.slice(0, 180 - suffix.length) + suffix, decisions, commentRequired: true, commentMaxLength: 1000 }
}

async function prepareApproval(ctx, args) {
  onlyKeys(args, ['taskId','processInstanceId','decision','comment'])
  const {taskId, processInstanceId, decision, comment} = args
  workflowId(taskId)
  workflowId(processInstanceId)
  if (!['agree','refuse'].includes(decision) || typeof comment !== 'string' || !comment.trim() || comment.length > 1000) throw new Error('请指定同意或驳回，并提供审批意见。')
  const page = await taskPage(ctx, { scope: 'pending', processInstanceId })
  const task = page.records.find(r => String(r.taskId) === taskId)
  if (!task) throw new Error('该单不在当前云智账号的指定流程待办中，请重新查询。')
  if (!availableDecisions(task).includes(decision)) {
    throw new Error('该决定未开放，或节点需要专用表单、指定人员、手签或会签，请在云智原页面核对。')
  }
  const row = publicTask(task)
  const label = decision === 'agree' ? '同意' : '驳回'
  const formData = { comments: comment.trim(), low_bpm_handleType: decision === 'agree' ? 'pass' : 'noPass' }
  return { previewText: ['云智案件审批：' + label, '流程流水号：' + (row.serialCode || '未返回'),
    '实例号：' + processInstanceId, '任务号：' + taskId, '当前节点：' + safeText(row.nodeName || task.nodeId),
    '申请人：' + safeText(row.applicant || '未返回'), '案号：' + safeText(row.caseNumber || '未返回'),
    ...(row.court ? ['受理机构：' + safeText(row.court)] : []),
    ...(row.claimPrincipal != null ? ['申报本金：' + safeText(row.claimPrincipal)] : []),
    '审批意见：' + safeText(formData.comments)].join('\n'), command: { args, row, decision,
      body: { taskId, nodeId: task.nodeId, formNodeId: '', processInstanceId, comments: formData.comments, formData: JSON.stringify(formData) } } }
}

export async function runFlow(ctx, name, args = {}) {
  if (name === 'case_form') {
    onlyKeys(args, [])
    const form = await loadForm(ctx)
    return { modelId, name: form.name, startFormId: form.formId, fields: form.fields.map(fieldInfo), restrictions: form.reasons }
  }
  if (name === 'my_case_tasks') {
    const { records, ...pagination } = await taskPage(ctx, args)
    const result = { ...pagination, records: records.map(publicTask) }
    if ((args.scope ?? 'pending') === 'pending') result.approvalItems = records.map(approvalItem).filter(Boolean)
    return result
  }
  if (name === 'prepare_case_submission') return prepareSubmission(ctx, args)
  if (name === 'prepare_case_approval') return prepareApproval(ctx, args)
  throw new Error('未知流程操作。')
}

export async function commitFlow(ctx, name, command) {
  if (!['prepare_case_submission','prepare_case_approval'].includes(name)) throw new Error('未知确认操作。')
  const latest = await runFlow(ctx, name, command.args)
  if (!isDeepStrictEqual(latest.command, command)) throw new Error('云智表单或待办已经变化，请重新生成预览。')
  if (name === 'prepare_case_approval') {
    await post(ctx, '/button/' + command.decision, [command.body])
    return { status: '云智已接受该节点审批', taskId: command.body.taskId, processInstanceId: command.body.processInstanceId,
      serialCode: command.row.serialCode, decision: command.decision, submittedComment: command.body.comments, caseNumber: command.row.caseNumber,
      next: '请查询我的已办及案件台账核对最终状态。' }
  }
  const { tableId, formId, definition, values, content } = command
  const record = id(await ctx.request('POST', online + '/dbform-data/save/' + tableId, { body: values }), '申报记录返回编号')
  const data = { ...values, ...content, id: record, low_bpm_dbFormData: { dataId: record, tableId },
    low_bpm_handleType: 'start', low_bpm_handleFormBatchCode: Date.now() + '_' + randomUUID() }
  try {
    const instance = workflowId(await post(ctx, '/workspace/start', { processDefinitionId: definition, formId,
      formNodeId: 'root', formData: JSON.stringify(data) }))
    return { status: '流程已发起', applicationRecordId: record, processInstanceId: instance, caseNumber: values.case_stage_no,
      next: '当前编号属于申报记录和流程，入库情况以案件台账回查为准。' }
  } catch (error) {
    throw new Error('申报记录 ' + record + ' 已保存，流程发起结果待核对。请查看本人发起列表及这张申报记录，避免重复填报。' + error.message)
  }
}
