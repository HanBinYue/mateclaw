export const caseLedgers = {
  defendant: { id: '2055265449468801026', title: '被告/被申请人案件台账' },
  plaintiff: { id: '2055265652561195010', title: '原告/申请人案件台账' },
}
const online = '/online/admin-api/online'
const safeFields = [
  'id', 'case_stage_no', 'case_ent_name', 'court_or_arbitral', 'case_cause', 'litigation_date',
  'case_state', 'trial_status', 'claim_amt_principal', 'claim_amt_interest', 'judgment_effective_date',
  'total_recovered_amt', 'total_executed_amt', 'create_dept', 'create_time',
]
const groupFields = ['case_state', 'trial_status', 'create_dept', 'litigation_month']
// Same local dates as the Yunzhi case list in China, independent of the MCP host's zone.
const dateParts = { timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit' }
const caseDate = new Intl.DateTimeFormat('sv-SE', dateParts)
const caseDateTime = new Intl.DateTimeFormat('sv-SE', {
  ...dateParts, hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23',
})
const dateColumns = new Map([['litigation_date', caseDate], ['judgment_effective_date', caseDate], ['create_time', caseDateTime]])
const annotations = { readOnlyHint: true, destructiveHint: false, idempotentHint: true }
const ledgerInput = { type: 'string', enum: Object.keys(caseLedgers), default: 'defendant',
  description: '被告/被申请人选 defendant，原告/申请人选 plaintiff。查两本台账时分别调用。' }
export const recordTools = [
  {
    name: 'case_records',
    description: '查询已入库的被告/被申请人或原告/申请人案件台账，按页显示业务摘要。可按完整案号或台账主键核对，流程实例号与台账主键须区分。',
    annotations,
    inputSchema: { type: 'object', additionalProperties: false, properties: {
      ledger: ledgerInput,
      page: { type: 'integer', minimum: 1, description: '页码，默认 1' },
      pageSize: { type: 'integer', minimum: 1, maximum: 20, description: '每页件数，默认 10' },
      caseNumber: { type: 'string', minLength: 1, maxLength: 160, description: '完整案号，精确比对' },
      recordId: { type: 'string', pattern: '^[0-9]{1,24}$', description: '台账记录 ID，保留原字符串' },
    } },
  },
  {
    name: 'case_statistics', description: '按所选台账汇总当前账号可见的被告/被申请人或原告/申请人案件，可按案件状态、审理状态、创建部门或诉讼月份分组并绘图。',
    annotations,
    inputSchema: { type: 'object', additionalProperties: false, properties: {
      ledger: ledgerInput,
      groupBy: { type: 'string', enum: groupFields, description: '默认案件状态 case_state。create_dept 是创建部门。' },
    } },
  },
]

const normalize = key => key.replaceAll('_', '').toLowerCase()
function scalar(value) {
  if (value == null) return ''
  if (typeof value === 'string') return value
  if (typeof value === 'number' && Number.isFinite(value) &&
      (!Number.isInteger(value) || Number.isSafeInteger(value))) return String(value)
  if (typeof value === 'boolean' || typeof value === 'bigint') return String(value)
  throw new Error('云智返回了无法准确读取的业务字段，请核对字段类型和大整数解析。')
}

async function getColumns(ctx, ledger) {
  const config = await ctx.request('GET', online + '/dbform/get/web-config', { query: { dbformId: ledger.id } })
  if (!Array.isArray(config?.fieldList)) throw new Error('无法读取案件台账的字段配置。')
  const hidden = new Set((config.webConfigRoleFieldVoList ?? [])
    .filter(role => role.enableState === 'N' || role.listIsView === 'N').map(role => role.fieldCode))
  const fields = new Map()
  for (const field of config.fieldList) {
    if (!field.webEntity || hidden.has(field.fieldCode) || field.webEntity.isShowList === 'N' ||
        field.webEntity.isDbSelect === 'N' || typeof field.fieldCode !== 'string') continue
    const key = safeFields.find(name => normalize(name) === normalize(field.fieldCode))
    if (key) fields.set(key, { key, code: field.fieldCode, title: field.fieldName || field.fieldCode,
      type: field.webEntity.controlType, dict: field.dictEntity ?? {} })
  }
  if (!fields.size) throw new Error('当前账号的案件台账没有可展示的摘要列。')
  return fields
}

async function pageFromCloud(ctx, ledger, pageNo, pageSize, filters = {}) {
  const data = await ctx.request('POST', online + '/dbform-data/list/' + ledger.id, {
    body: { ...filters, pageNo, pageSize, column: 'id', order: 'desc' },
  })
  const total = Number(data?.total)
  if (data?.total == null || !Number.isSafeInteger(total) || total < 0 || !Array.isArray(data.records) ||
      data.records.length > pageSize || data.records.some(row => !row || typeof row !== 'object' || Array.isArray(row))) {
    throw new Error('云智未返回预期的案件台账分页数据。')
  }
  return { total, rows: data.records }
}

function sourceFor(field) {
  const { dict, type } = field
  if (type === 'deptSelect' || type === 'userSelect') return type
  if (dict.dictTable && dict.dictCode) return 'related'
  if (dict.dictCode) return 'dictionary'
  if (field.key === 'create_dept') return 'deptSelect'
  return null
}

function codesFor(value) {
  const parts = Array.isArray(value) ? value.map(scalar) : scalar(value).split(',')
  return [...new Set(parts.map(code => code.trim()).filter(Boolean))]
}

// Every lookup is limited to the values or dictionary types used by this response.
async function namesFor(ctx, field, codes) {
  const result = new Map()
  const source = sourceFor(field)
  if (!codes.size || !source) return result
  const remember = (list, key, label) => {
    for (const row of list) {
      const code = scalar(row[key] ?? row.id)
      const text = scalar(row[label])
      if (text && codes.has(code)) result.set(code, text)
    }
  }
  try {
    if (source === 'dictionary') {
      const list = await ctx.request('GET', '/system/dict/data/type/' + encodeURIComponent(field.dict.dictCode))
      remember(list, 'dictValue', 'dictLabel')
    } else {
      const values = [...codes]
      for (let offset = 0; offset < values.length; offset += 80) {
        const batch = values.slice(offset, offset + 80)
        if (source === 'deptSelect') {
          const deptIds = batch.filter(code => /^\d+$/.test(code))
          if (deptIds.length) {
            const list = await ctx.request('GET', '/system/dept/optionselect', { query: { deptIds: deptIds.join(',') } })
            remember(list, 'deptId', 'deptName')
          }
        } else {
          const { dictCode: code, dictTable: dbformId, dictText } = field.dict
          const label = dictText || code
          const spec = source === 'userSelect' ? { userIdList: batch } :
            { dbformId, code, label, fieldList: [...new Set([code, label])], dataList: batch }
          const data = await ctx.request('POST', online + '/dbform/get/table-label', {
            body: { jeeLowCode_dictLabel: await ctx.encodeDictLabels([spec]) },
          })
          if (source === 'userSelect') remember(data.userList, 'user_id', 'nick_name')
          else remember(data[dbformId + '&' + label], code, label)
        }
      }
    }
  } catch {
    // The source table remains useful when the account can read a code but not its directory entry.
  }
  return result
}

function scalarText(field, raw) {
  const value = scalar(raw)
  const formatter = dateColumns.get(field.key)
  return formatter && /^\d{13}$/.test(value) ? formatter.format(Number(value)) : value
}

function display(field, raw, names) {
  if (!sourceFor(field)) {
    const value = scalarText(field, raw)
    if ((field.key === 'case_state' || field.key === 'trial_status') && /^\d+$/.test(value)) {
      return '未解析（' + value + '）'
    }
    return value
  }
  return codesFor(raw).map(code => names.get(code) ?? ('未解析（' + code + '）')).join('、')
}

function mcpResult(summary, blocks) {
  return { content: [{ type: 'text', text: JSON.stringify(summary) }],
    ...(blocks.length ? { structuredContent: { mateclawUi: { version: 1, blocks } } } : {}) }
}

async function readRecords(ctx, ledger, fields, args) {
  const { caseNumber, recordId, page = 1, pageSize = 10 } = args
  if (!Number.isSafeInteger(page) || page < 1 || !Number.isInteger(pageSize) || pageSize < 1 || pageSize > 20) {
    throw new Error('请使用有效页码，每页可显示 1 至 20 件。')
  }
  const filters = {}
  if (caseNumber !== undefined) {
    if (typeof caseNumber !== 'string' || !caseNumber.trim() || caseNumber.length > 160) throw new Error('请输入完整案号。')
    const field = fields.get('case_stage_no')
    if (!field) throw new Error('该账号的台账列表没有可见的案号列。')
    filters[field.code] = caseNumber.trim()
  }
  if (recordId !== undefined) {
    if (typeof recordId !== 'string' || !/^\d{1,24}$/.test(recordId)) throw new Error('请输入准确的台账主键。')
    filters.id = recordId
  }
  const { total, rows } = await pageFromCloud(ctx, ledger, page, pageSize, filters)
  if (rows.some(row => Object.entries(filters).some(([key, value]) => scalar(row[key]) !== value))) {
    throw new Error('云智列表未按指定案号或台账主键精确过滤，无法据此核实这张单据。')
  }
  const columns = [...fields.values()].filter(field => !rows.length || rows.some(row => Object.hasOwn(row, field.code)))
  const byField = new Map()
  for (const field of columns.filter(field => sourceFor(field))) {
    const codes = new Set(rows.flatMap(row => codesFor(row[field.code])))
    byField.set(field.code, await namesFor(ctx, field, codes))
  }
  const data = rows.map(row => Object.fromEntries(columns.map(field =>
    [field.code, display(field, row[field.code], byField.get(field.code))])))
  const headings = columns.map(({code, title}) => ({ key: code, label: title }))
  return mcpResult({ 表名: ledger.title, 符合条件总件数: total, 页码: page, 字段: headings, 记录: data },
    data.length ? [{ type: 'table', title: ledger.title, data: { columns: headings, rows: data } }] : [])
}

async function statistics(ctx, ledger, fields, { groupBy = 'case_state' }) {
  if (!groupFields.includes(groupBy)) throw new Error('不支持此案件统计维度。')
  const monthly = groupBy === 'litigation_month'
  const field = fields.get(monthly ? 'litigation_date' : groupBy)
  if (!field) throw new Error('所选统计维度未出现在当前账号可见的案件台账列中。')
  const groups = new Map()
  const ids = new Set()
  const codes = new Set()
  const size = 100
  let total
  let processed = 0
  let hasField = false
  for (let page = 1; ; page++) {
    const part = await pageFromCloud(ctx, ledger, page, size)
    total ??= part.total
    if (total !== part.total || part.rows.length !== Math.min(size, total - processed)) {
      throw new Error('案件台账在分页期间发生变化或分页不完整，请重新查询。')
    }
    for (const row of part.rows) {
      const id = scalar(row.id)
      if (!id && total > size) throw new Error('云智没有返回分页核对所需的记录标识，无法核实全量统计。')
      if (id && ids.has(id)) throw new Error('云智分页出现重复台账记录，无法核实统计。')
      if (id) ids.add(id)
      hasField ||= Object.hasOwn(row, field.code)
      const value = row[field.code]
      let tokens
      if (monthly) {
        const text = scalarText(field, value)
        tokens = text ? [text.match(/^(\d{4}-(?:0[1-9]|1[0-2]))(?:$|[- T])/)?.[1] || '日期未解析'] : []
      } else {
        tokens = sourceFor(field) ? codesFor(value).sort() : [scalar(value)].filter(Boolean)
      }
      for (const token of tokens) codes.add(token)
      // Multi-select combinations count as a single category, so the sum always equals the case count.
      const key = JSON.stringify(tokens)
      groups.set(key, (groups.get(key) ?? 0) + 1)
    }
    processed += part.rows.length
    if (processed === total) break
  }
  if (total && !hasField) throw new Error('案件记录未返回所选统计字段，无法划分组别。')
  const names = monthly ? new Map() : await namesFor(ctx, field, codes)
  const counts = [...groups].map(([key, count]) => {
    const tokens = JSON.parse(key)
    const label = (monthly ? tokens.join('、') : display(field, sourceFor(field) ? tokens : tokens[0], names)) || '未填写'
    return { label, count, codes: tokens }
  })
  const duplicates = new Set(), labels = new Set()
  for (const item of counts) {
    if (labels.has(item.label)) duplicates.add(item.label)
    labels.add(item.label)
  }
  for (const item of counts) if (duplicates.has(item.label)) item.label += '（' + item.codes.join('、') + '）'
  counts.sort((a, b) => monthly ? a.label.localeCompare(b.label) : b.count - a.count || a.label.localeCompare(b.label))
  const title = ledger.title + ' · 按' + field.title + (monthly ? '月份' : '') + '统计案件数量'
  const distribution = counts.map(({ label, count }) => ({ label, count }))
  return mcpResult({ 表名: ledger.title, 统计: title, 案件总数: total, 分布: distribution }, total ? [{
    type: 'echarts', title, data: { tooltip: { trigger: 'axis', renderMode: 'richText' },
      grid: { containLabel: true }, xAxis: { type: 'category', data: counts.map(group => group.label) },
      yAxis: { type: 'value', name: '件', minInterval: 1 }, series: [{ type: 'bar', name: '案件数', data: counts.map(group => group.count) }] },
  }] : [])
}

export async function runRecords(ctx, name, args = {}) {
  if (!recordTools.some(tool => tool.name === name)) throw new Error('未知的案件台账工具。')
  const { ledger: key = 'defendant' } = args
  if (typeof key !== 'string' || !Object.hasOwn(caseLedgers, key)) {
    throw new Error('请选择被告/被申请人（defendant）或原告/申请人（plaintiff）案件台账。')
  }
  const ledger = caseLedgers[key]
  const fields = await getColumns(ctx, ledger)
  return name === 'case_records' ? readRecords(ctx, ledger, fields, args) : statistics(ctx, ledger, fields, args)
}
