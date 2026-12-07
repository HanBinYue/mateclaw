const year = { type: 'integer', minimum: 1900, maximum: 2100 }
const annotations = { readOnlyHint: true, destructiveHint: false, idempotentHint: true }
export const reportTools = [
  { name: 'company_workforce_report', description: '查询若依在岗员工总人数、性别和周岁年龄段分布，返回统计日和两张图。', annotations,
    inputSchema: { type: 'object', properties: {}, additionalProperties: false } },
  { name: 'company_operations_report', description: '按可选起止年份查询若依年度经营记录。返回营业收入、经营成本、经营差额、差额率、产量和订单，以及趋势图。', annotations,
    inputSchema: { type: 'object', properties: { fromYear: year, toYear: year }, additionalProperties: false } },
]

function error(text) {
  return { isError: true, content: [{ type: 'text', text }] }
}

function chart(title, option) {
  return { type: 'echarts', title, data: option }
}

function distribution(rows, total) {
  if (!Array.isArray(rows) || !rows.length || !rows.every(r => typeof r.label === 'string' &&
      r.label.length > 0 && Number.isSafeInteger(r.count) && r.count >= 0) ||
      rows.reduce((sum, r) => sum + r.count, 0) !== total) throw new Error('invalid distribution')
  return rows.map(({ label, count }) => ({ label, count }))
}

function workforce(data) {
  if (!Number.isSafeInteger(data.total) || data.total < 0 || !/^\d{4}-\d{2}-\d{2}$/.test(data.asOf)) {
    throw new Error('invalid headcount')
  }
  const gender = distribution(data.gender, data.total)
  const ageBands = distribution(data.ageBands, data.total)
  const blocks = [
    chart('员工性别分布（人）', { tooltip: { trigger: 'item' }, legend: { bottom: 0 },
      series: [{ name: '人数', type: 'pie', radius: ['35%', '65%'], data: gender.map(r => ({ name: r.label, value: r.count })) }] }),
    chart('员工年龄构成（人）', { tooltip: { trigger: 'axis' }, grid: { containLabel: true },
      xAxis: { type: 'category', data: ageBands.map(r => r.label) }, yAxis: { type: 'value', minInterval: 1 },
      series: [{ name: '人数', type: 'bar', data: ageBands.map(r => r.count) }] }),
  ]
  return { summary: { asOf: data.asOf, total: data.total, gender, ageBands }, blocks }
}

const measures = {
  revenue: '营业收入（万元）', operatingCost: '经营成本（万元）', operatingSurplus: '经营差额（万元）',
  surplusMarginPct: '差额率（%）', outputUnits: '产量（件）', ordersCount: '订单（笔）',
}

function operations(data) {
  if (!Array.isArray(data.rows)) throw new Error('invalid report')
  const rows = data.rows.map(row => {
    if (!Number.isInteger(row.year)) throw new Error('invalid year')
    const item = { year: row.year }
    for (const key of Object.keys(measures)) {
      const value = row[key]
      if (key === 'surplusMarginPct' && value === null) item[key] = null
      else if (typeof value === 'number' && Number.isFinite(value)) item[key] = value
      else throw new Error('invalid metric')
    }
    return item
  })
  const blocks = []
  if (rows.length) {
    const axis = { type: 'category', data: rows.map(r => String(r.year)) }
    const series = (key, type, yAxisIndex = 0) => ({ name: measures[key], type, yAxisIndex, data: rows.map(r => r[key]) })
    const common = { tooltip: { trigger: 'axis' }, legend: { bottom: 0 }, grid: { bottom: 65, containLabel: true }, xAxis: axis }
    blocks.push(chart('年度经营收支', { ...common, yAxis: { type: 'value', name: '万元' },
      series: [series('revenue', 'bar'), series('operatingCost', 'bar'), series('operatingSurplus', 'line')] }),
    chart('年度产量和订单', { ...common, yAxis: [{ type: 'value', name: '件' }, { type: 'value', name: '笔' }],
      series: [series('outputUnits', 'bar'), series('ordersCount', 'line', 1)] }))
  }
  if (rows.length && rows.length <= 200) {
    blocks.push({ type: 'table', title: '年度经营明细', data: {
      columns: Object.entries({ year: '年度', ...measures }).map(([key, label]) => ({ key, label })), rows,
    } })
  }
  return { summary: { units: measures, rows }, blocks }
}

export async function readReport(name, args, origin, request, signal) {
  const people = name === 'company_workforce_report'
  const { __mateclaw_token__: token, ...filters } = args
  if (typeof token !== 'string' || token.length > 16384 || !/^[\w-]+\.[\w-]+\.[\w-]+$/.test(token)) {
    return error('缺少 MateClaw 已登录网页用户的签名身份，无法读取公司报表。')
  }
  const url = new URL('/company/integration/reports/' + (people ? 'workforce' : 'operations'), origin)
  for (const [key, value] of Object.entries(filters)) {
    if (people || !['fromYear', 'toYear'].includes(key) || !Number.isInteger(value) || value < 1900 || value > 2100) {
      return error('人员报表无需参数。经营报表仅接受 1900–2100 的起止年份。')
    }
    url.searchParams.set(key, String(value))
  }
  if (filters.fromYear > filters.toYear) return error('开始年份不能晚于结束年份。')
  try {
    const response = await request(url, { method: 'GET', headers: { Accept: 'application/json', 'X-MateClaw-Token': token },
      redirect: 'error', signal: AbortSignal.any([signal, AbortSignal.timeout(10000)]) })
    const body = await response.json().catch(() => null)
    const code = response.ok ? body?.code : response.status
    if (code === 401) {
      // Only inspect the claim shape to explain an upstream rejection. RuoYi alone authenticates the caller.
      let claims
      try { claims = JSON.parse(Buffer.from(token.split('.')[1], 'base64url').toString('utf8')) } catch {}
      if (claims?.channel_type === 'web' && claims.trust === 'authenticated' && !Object.hasOwn(claims, 'web_user_id')) {
        return error('若依返回 401。本次网页凭证缺少稳定用户编号 web_user_id。请检查 MateClaw 后端是否已加载网页报表版本，及本次工具调用是否携带登录用户 ID。')
      }
      return error('若依返回 401，未接受本次网页身份凭证。请检查两端的签名配置、渠道和凭证有效期。')
    }
    if (code === 403) {
      if (body?.msg === '当前 MateClaw 网页账号尚未绑定若依报表用户') {
        return error('若依返回 403，当前网页账号没有生效的若依报表绑定。请核对该账号的绑定和若依已加载的配置。')
      }
      if (body?.msg === '当前若依账号无权查看公司汇总报表') {
        return error('若依返回 403，已找到账号绑定，请检查对应若依账号是否启用并具备 company:report:query 权限。')
      }
      return error('若依返回 403，拒绝本次报表访问。')
    }
    if (code !== 200) return error('若依报表接口未成功返回，请检查当前报表服务。')
    const { summary, blocks } = people ? workforce(body.data) : operations(body.data)
    return { content: [{ type: 'text', text: JSON.stringify(summary) }],
      ...(blocks.length ? { structuredContent: { mateclawUi: { version: 1, blocks } } } : {}) }
  } catch {
    return error('未能读取完整的若依报表数据，无法生成本次统计。')
  }
}
