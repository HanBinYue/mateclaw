import assert from 'node:assert/strict'
import test from 'node:test'
import { cloudLogin } from './client.mjs'
import { createCaseHandler } from './server.mjs'

test('MCP 环境变量整对替换旧登录；缺项和脱敏占位值会被拒绝', () => {
  const legacy = { YUNZHI_TOKEN: 'old-token', YUNZHI_CLIENT_ID: 'old-client' }
  const edit = { YUNZHI_TOKEN: 'Bearer new-token', YUNZHI_CLIENT_ID: 'new-client' }
  assert.deepEqual(cloudLogin({}, legacy), legacy)
  assert.deepEqual(cloudLogin(edit, legacy), { YUNZHI_TOKEN: 'new-token', YUNZHI_CLIENT_ID: 'new-client' })
  for (const invalid of [{ YUNZHI_CLIENT_ID: 'new-client' }, { YUNZHI_TOKEN: 'new-token' },
    { ...edit, YUNZHI_TOKEN: 'Bearer ' }, { ...edit, YUNZHI_TOKEN: 'ne****en' }, { ...edit, YUNZHI_CLIENT_ID: '' }]) {
    assert.throws(() => cloudLogin(invalid, legacy), /YUNZHI_TOKEN 和 YUNZHI_CLIENT_ID/)
  }
})

test('只有可办理的待办提供选择，两种决定都在确认后传送预览中的审批意见', async () => {
  const modelId = '2054735909982089217'
  const processDefinitionId = 'JeeLowCode_' + modelId + ':1:demo'
  const processInstanceId = 'demo-instance'
  const openTask = { taskId: 'task-1', processInstanceId, processDefinitionId, nodeId: 'step1',
    nodeName: '审核', nodeProperties: { btnAuth: { noPass: { bool: true } } } }
  const tasks = [openTask, { ...openTask, taskId: 'task-2', nodeProperties: { btnAuth: { noPass: { bool: false } } } },
    { ...openTask, taskId: 'task-3', nodeProperties: { isSign: 'Y' } }]
  const writes = []
  let reference
  const handle = createCaseHandler({
    identify: () => ({ conversation: 'sample', reference }),
    openClient: () => ({ close() {}, request(method, path, { body }) {
      assert.equal(method, 'POST')
      if (path.endsWith('/workspace/detail')) return { id: modelId, processDefinitionId, modelName: '被告审批' }
      if (path.endsWith('/workspace/todo-list') || path.endsWith('/workspace/done-list')) return { records: tasks, total: 3 }
      assert.match(path, /\/button\/(agree|refuse)$/)
      writes.push({ path, body })
    } }),
  })
  const pending = await handle('my_case_tasks')
  const [block] = pending.structuredContent.mateclawUi.blocks
  assert.equal(block.type, 'approval-tasks')
  assert.deepEqual(block.data.items.map(({ target, decisions, commentRequired, commentMaxLength }) =>
    [target.taskId, decisions, commentRequired, commentMaxLength]),
    [['task-1', ['agree','refuse'], true, 1000], ['task-2', ['agree'], true, 1000]])
  assert.equal((await handle('my_case_tasks', { scope: 'done' })).structuredContent, undefined)
  assert.equal((await handle('prepare_case_approval', { taskId: 'task-2', processInstanceId, decision: 'refuse', comment: '退回' })).isError, true)
  for (const [index, decision] of ['agree', 'refuse'].entries()) {
    const comment = decision === 'agree' ? '材料完整，同意办理。' : '发票金额不符，请修改。'
    const args = { taskId: openTask.taskId, processInstanceId, decision }
    assert.equal((await handle('prepare_case_approval', { ...args, comment: ' ' })).isError, true)
    const prepared = await handle('prepare_case_approval', { ...args, comment })
    const { confirmationPreview } = JSON.parse(prepared.content[0].text)
    assert.ok(confirmationPreview.text.includes(comment))
    assert.equal(writes.length, index)
    reference = confirmationPreview.ref
    const result = await handle('confirm_case_approval')
    assert.equal(JSON.parse(result.content[0].text).submittedComment, comment)
    assert.equal(writes.length, index + 1)
    assert.ok(writes[index].path.endsWith('/button/' + decision))
    const [body] = writes[index].body
    assert.equal(body.comments, comment)
    assert.deepEqual(JSON.parse(body.formData), { comments: comment, low_bpm_handleType: decision === 'agree' ? 'pass' : 'noPass' })
    reference = undefined
  }
})

test('只有同会话收到的同类确认可消费草稿，写入结果未知也不会自动重发', async () => {
  const issued = new Map([['display', { conversation: 'first' }]])
  let attempts = 0
  const handle = createCaseHandler({
    identify(token) {
      if (!issued.has(token)) throw new Error('未收到平台身份')
      return issued.get(token)
    },
    openClient: () => ({ close() {} }),
    readFlow: async () => ({ previewText: '申请测试案件', command: { number: '测试案号' } }),
    writeFlow: async () => { attempts++; throw new Error('请求中断') },
  })
  const result = await handle('prepare_case_submission', { __mateclaw_token__: 'display' })
  const { confirmationPreview } = JSON.parse(result.content[0].text)
  const reference = confirmationPreview.ref
  assert.match(confirmationPreview.text, /请单独回复「确认提交」$/)
  issued.set('confirm', { conversation: 'first', reference })
  issued.set('other', { conversation: 'second', reference })
  assert.ok((await handle('confirm_case_submission', { reference })).isError)
  assert.ok((await handle('confirm_case_submission', { __mateclaw_token__: 'other' })).isError)
  assert.ok((await handle('confirm_case_approval', { __mateclaw_token__: 'confirm' })).isError)
  assert.equal(attempts, 0)
  const replies = await Promise.all([1,2].map(() => handle('confirm_case_submission', { __mateclaw_token__: 'confirm' })))
  assert.equal(attempts, 1)
  assert.ok(replies.every(reply => reply.isError))
  assert.match(replies[0].content[0].text, /先在云智核对/)
})

test('被告申报表兼作查询入口时可读字段并预览，禁用提交或绑定其他业务表时拒绝起草', async () => {
  const modelId = '2054735909982089217', tableId = '2055265449468801026'
  const column = { claim_amt_principal: { label: '申报本金', type: 'number', required: true } }
  const form = { tableDesignId: tableId, isSubmitTable: true, column }
  const config = { dbForm: { id: tableId, tableName: 'cm_defendant_case_record' },
    fieldList: [{ fieldCode: 'claim_amt_principal', fieldType: 'BigDecimal' }] }
  const client = { close() {}, request(method, path, { query } = {}) {
    if (method === 'POST' && path.endsWith('/workspace/detail')) return {
      id: modelId, processDefinitionId: 'JeeLowCode_' + modelId + ':1:demo', modelName: '被告审批',
      modelConfig: {}, formConfig: { root: '123' },
    }
    assert.equal(method, 'GET')
    if (path.endsWith('/desform/detail')) return { desformJson: form }
    if (path.endsWith('/dbform/get/web-config')) {
      assert.equal(query.dbformId, tableId)
      return config
    }
    assert.ok(path.endsWith('/bpm/model/mylist'))
    return { cases: { modelList: [{ id: modelId }] } }
  } }
  const handle = createCaseHandler({ identify: () => ({ conversation: 'case-draft' }), openClient: () => client })
  const details = JSON.parse((await handle('case_form')).content[0].text)
  assert.deepEqual(details.fields, [{ key: 'claim_amt_principal', label: '申报本金', required: true, type: 'number' }])
  const args = { fields: { claim_amt_principal: 0 } }
  const draft = JSON.parse((await handle('prepare_case_submission', args)).content[0].text)
  assert.match(draft.confirmationPreview.text, /申报本金："0"/)
  assert.equal(draft.confirmationMessage, '确认提交')

  for (const tableName of ['cm_defendant_case', 'cm_plaintiff_case_record']) {
    config.dbForm.tableName = tableName
    const rejected = await handle('prepare_case_submission', args)
    assert.equal(rejected.isError, true)
    assert.match(rejected.content[0].text, /与被告案件申报记录表不一致/)
  }
  config.dbForm.tableName = 'cm_defendant_case_record'
  form.isSubmitTable = false
  const disabled = await handle('prepare_case_submission', args)
  assert.equal(disabled.isError, true)
  assert.match(disabled.content[0].text, /未启用提交/)
})

test('台账明细和统计使用所选台账的字段权限和分页地址，旧调用默认查被告', async () => {
  const defendant = '2055265449468801026', plaintiff = '2055265652561195010'
  const calls = []
  const root = '/online/admin-api/online'
  const client = { close() {}, request(method, path, { query, body }) {
    if (method === 'GET' && path === root + '/dbform/get/web-config') {
      calls.push(['columns', query.dbformId])
      return {
        fieldList: ['case_state', 'case_cause', 'litigation_date', 'case_stage_no'].map(fieldCode => ({ fieldCode, webEntity: {} })),
        webConfigRoleFieldVoList: query.dbformId === plaintiff ? [{ fieldCode: 'case_cause', listIsView: 'N' }] : [],
      }
    }
    assert.equal(method, 'POST')
    assert.equal(body.pageNo, 1)
    const table = path.slice(path.lastIndexOf('/') + 1)
    assert.ok([defendant, plaintiff].includes(table))
    assert.equal(path, root + '/dbform-data/list/' + table)
    calls.push(['rows', table])
    if (table === defendant) {
      return { total: 1, records: [{ case_state: '已办结', case_cause: '测试案由', litigation_date: '2026-11-28' }] }
    }
    return { total: 2, records: [
      { case_state: '审理中', case_cause: '测试案由', litigation_date: 1796572800000, case_stage_no: '1796572800000' },
      // UTC 11 月 30 日 16 时是中国本地 12 月 1 日零时。
      { case_state: '审理中', case_cause: '测试案由', litigation_date: 1796054400000, case_stage_no: '案-2' },
    ] }
  } }
  const handle = createCaseHandler({ identify: () => ({ conversation: 'ledger' }), openClient: () => client })
  const defaultResult = JSON.parse((await handle('case_records')).content[0].text)
  assert.equal(defaultResult.表名, '被告/被申请人案件台账')
  assert.deepEqual(defaultResult.记录, [{ case_state: '已办结', case_cause: '测试案由', litigation_date: '2026-11-28' }])
  const plaintiffResult = await handle('case_records', { ledger: 'plaintiff' })
  const page = JSON.parse(plaintiffResult.content[0].text)
  assert.equal(page.表名, '原告/申请人案件台账')
  assert.deepEqual(page.记录, [
    { case_state: '审理中', litigation_date: '2026-12-07', case_stage_no: '1796572800000' },
    { case_state: '审理中', litigation_date: '2026-12-01', case_stage_no: '案-2' },
  ])
  assert.equal(plaintiffResult.structuredContent.mateclawUi.blocks[0].title, page.表名)
  const stats = JSON.parse((await handle('case_statistics', { ledger: 'plaintiff', groupBy: 'litigation_month' })).content[0].text)
  assert.equal(stats.表名, page.表名)
  assert.deepEqual(stats.分布, [{ label: '2026-12', count: 2 }])
  const isoStats = JSON.parse((await handle('case_statistics', { groupBy: 'litigation_month' })).content[0].text)
  assert.deepEqual(isoStats.分布, [{ label: '2026-11', count: 1 }])
  assert.equal((await handle('case_records', { ledger: 'unknown' })).isError, true)
  assert.deepEqual(calls, [
    ['columns', defendant], ['rows', defendant], ['columns', plaintiff], ['rows', plaintiff],
    ['columns', plaintiff], ['rows', plaintiff], ['columns', defendant], ['rows', defendant],
  ])
})
