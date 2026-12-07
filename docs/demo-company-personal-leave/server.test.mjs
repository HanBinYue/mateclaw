import assert from 'node:assert/strict'
import test from 'node:test'
import { fileURLToPath } from 'node:url'
import { Client } from '@modelcontextprotocol/sdk/client/index.js'
import { StdioClientTransport } from '@modelcontextprotocol/sdk/client/stdio.js'
import { InMemoryTransport } from '@modelcontextprotocol/sdk/inMemory.js'
import { createServer } from './server.mjs'

const name = 'my_leave_records'
const prepare = 'prepare_leave_request'
const confirm = 'confirm_leave_request'
const draftId = 'FD0011223344'
const application = { startDate: '2026-12-07', startPeriod: 'PM', endDate: '2026-12-07', endPeriod: 'PM', reason: '个人事务' }
// The target API is mocked here; these fixtures exercise claim routing without signing.
const proofWith = claims => 'test.' + Buffer.from(JSON.stringify(claims)).toString('base64url') + '.proof'
const employeeProof = proofWith({ sub: 'employee' })
const managerProof = proofWith({ sub: 'manager' })
const confirmed = ref => proofWith({ sub: 'employee', confirmed_action_ref: ref })
const withProof = proof => ({ name, arguments: { __mateclaw_token__: proof } })

async function localClient(t, request) {
  const [clientSide, serverSide] = InMemoryTransport.createLinkedPair()
  const client = new Client({ name: 'test', version: '1' })
  await createServer({ request }).connect(serverSide)
  t.after(() => client.close())
  await client.connect(clientSide)
  return client
}

test('stdio service discovers the query, draft and confirmation tools without credentials', async t => {
  const client = new Client({ name: 'test', version: '1' })
  await client.connect(new StdioClientTransport({
    command: process.execPath,
    args: [fileURLToPath(new URL('./server.mjs', import.meta.url))],
  }))
  t.after(() => client.close())
  const { tools } = await client.listTools()
  assert.deepEqual(tools.map(tool => tool.name), ['leave', 'overtime', 'trip', 'reimbursement'].flatMap(kind =>
    [`my_${kind}_records`, `prepare_${kind}_request`, `confirm_${kind}_request`])
    .concat('my_pending_approvals', 'prepare_approval_decision', 'confirm_approval_decision',
      'company_workforce_report', 'company_operations_report'))
  assert.equal(tools[0].annotations.readOnlyHint, true)
  assert.equal(tools[1].annotations.readOnlyHint, false)
  assert.deepEqual(tools[2].inputSchema.required, [])
  assert.equal((await client.callTool({ name, arguments: {} })).isError, true)
})

test('a manager can preview and confirm exactly one assigned decision with its own confirmation phrase', async t => {
  const id = 'EA0199001111'
  const decision = { kind: 'trip', id: 51, approve: false, comment: '请改为周三出发' }
  const record = { kind: 'trip', id: 51, applicantName: '陈禾', approverName: '杨一帆', status: 'PENDING',
    startDate: '2026-12-07', endDate: '2026-12-08', destination: '武汉', reason: '项目联调' }
  const records = [...Array.from({ length: 30 }, (_, index) => ({ ...record, id: index + 1 })), record]
  const draft = { ...decision, record, draftId: id, expiresAt: '2026-12-04T12:00:00Z' }
  const proof = proofWith({ sub: 'manager', confirmed_action_ref: id })
  const paths = []
  const client = await localClient(t, async (url, options) => {
    const path = url.pathname.replace('/company/integration/dingtalk/approval/', '')
    paths.push(path + url.search)
    assert.equal(options.headers['X-MateClaw-Token'], path.endsWith('/confirm') ? proof : managerProof)
    if (path === 'pending') return Response.json({ code: 200, data: records })
    if (path === 'drafts') {
      assert.deepEqual(JSON.parse(options.body), decision)
      return Response.json({ code: 200, data: draft })
    }
    assert.equal(path, 'drafts/' + id + '/confirm')
    assert.equal(options.body, undefined)
    return Response.json({ code: 200, data: { ...record, status: 'REJECTED', comment: decision.comment } })
  })
  const call = (name, token, args = {}) => client.callTool({ name, arguments: { ...args, __mateclaw_token__: token } })
  const pending = await call('my_pending_approvals', managerProof)
  const firstPage = JSON.parse(pending.content[0].text)
  assert.deepEqual(firstPage.records, records)
  assert.deepEqual(firstPage.pagination, { page: 1, pageSize: 30, total: 31, totalPages: 2, nextPage: 2 })
  const [block] = pending.structuredContent.mateclawUi.blocks
  assert.equal(block.type, 'approval-tasks')
  assert.deepEqual(block.data.items.map(item => item.target.id), records.slice(0, 30).map(row => row.id))
  const next = await call('my_pending_approvals', managerProof, { kind: 'trip', page: firstPage.pagination.nextPage })
  assert.deepEqual(JSON.parse(next.content[0].text), { pagination: { page: 2, pageSize: 30, total: 31, totalPages: 2, nextPage: null }, records: [record] })
  assert.deepEqual(next.structuredContent.mateclawUi.blocks[0].data.items, [{ target: { system: 'ruoyi', kind: 'trip', id: 51 }, label: '出差单 #51 · 陈禾',
    decisions: ['agree', 'refuse'], commentRequired: false, commentMaxLength: 500 }])
  const filtered = await call('my_pending_approvals', managerProof, { kind: 'trip' })
  assert.deepEqual(JSON.parse(filtered.content[0].text).records, records)
  const empty = await call('my_pending_approvals', managerProof, { page: 3 })
  assert.equal(empty.structuredContent, undefined)
  assert.deepEqual(JSON.parse(empty.content[0].text).records, [])
  const data = JSON.parse((await call('prepare_approval_decision', managerProof, decision)).content[0].text)
  assert.equal(data.confirmationMessage, '确认审批')
  assert.equal(data.confirmationPreview.ref, id)
  assert.match(data.confirmationPreview.text, /陈禾[\s\S]*#51[\s\S]*武汉[\s\S]*驳回[\s\S]*请改为周三出发[\s\S]*请单独回复「确认审批」$/)
  assert.ok(!data.confirmationPreview.text.includes(id))
  for (const [name, token, args] of [
    ['my_pending_approvals', managerProof, { approverId: 50 }],
    ['my_pending_approvals', managerProof, { kind: 'pending?approverId=50' }],
    ['my_pending_approvals', managerProof, { page: 0 }],
    ['confirm_approval_decision', confirmed('A10199001111'), {}],
    ['confirm_approval_decision', managerProof, {}],
    ['confirm_approval_decision', proof, { draftId: id }],
    ['prepare_approval_decision', proof, decision],
    ['confirm_leave_request', proof, {}],
  ]) assert.equal((await call(name, token, args)).isError, true)
  assert.deepEqual(paths, ['pending', 'pending?kind=trip', 'pending?kind=trip', 'pending', 'drafts'])
  const result = JSON.parse((await call('confirm_approval_decision', proof)).content[0].text)
  assert.equal(result.record.status, 'REJECTED')
  assert.equal(result.record.comment, decision.comment)
})

test('report tools restrict inputs and render only business aggregates returned by RuoYi', async t => {
  const calls = []
  const client = await localClient(t, async (url, options) => {
    calls.push(url.pathname + url.search)
    assert.equal(options.method, 'GET')
    assert.equal(options.headers['X-MateClaw-Token'], employeeProof)
    if (url.pathname.endsWith('workforce')) return Response.json({ code: 200, data: {
      asOf: '2025-12-01', total: 2, gender: [{ label: '女', count: 2 }], ageBands: [{ label: '25岁以下', count: 2 }],
    } })
    if (url.searchParams.get('toYear') === '2022') return Response.json({ code: 403 })
    return Response.json({ code: 200, data: { rows: [{ year: 2021, revenue: 0, operatingCost: 2,
      operatingSurplus: -2, surplusMarginPct: null, outputUnits: 3, ordersCount: 1, revision: 4 }] } })
  })
  const read = (name, args) => client.callTool({ name, arguments: args })
  const proof = { __mateclaw_token__: employeeProof }
  assert.equal((await read('company_workforce_report', {})).isError, true)
  assert.equal((await read('company_workforce_report', { ...proof, userId: 2001 })).isError, true)
  assert.equal((await read('company_operations_report', { ...proof, fromYear: 2025, toYear: 2021 })).isError, true)
  assert.deepEqual(calls, [])
  const people = await read('company_workforce_report', proof)
  assert.equal(people.structuredContent.mateclawUi.blocks[0].data.series[0].data[0].value, 2)
  const result = await read('company_operations_report', { ...proof, fromYear: 2021 })
  const row = result.structuredContent.mateclawUi.blocks.at(-1).data.rows[0]
  assert.equal(row.operatingSurplus, -2)
  assert.equal(row.surplusMarginPct, null)
  assert.deepEqual(calls, ['/company/integration/reports/workforce', '/company/integration/reports/operations?fromYear=2021'])
  const denied = await read('company_operations_report', { ...proof, toYear: 2022 })
  assert.equal(denied.isError, true)
  assert.equal(denied.structuredContent, undefined)
})

test('report denials distinguish missing signed account ID, missing binding and missing permission', async t => {
  const oldWebProof = proofWith({ channel_type: 'web', trust: 'authenticated', sub: '1' })
  const responses = [
    Response.json({ code: 401 }, { status: 401 }),
    Response.json({ code: 403, msg: '当前 MateClaw 网页账号尚未绑定若依报表用户' }, { status: 403 }),
    Response.json({ code: 403, msg: '当前若依账号无权查看公司汇总报表' }),
    Response.json({ code: 200, msg: oldWebProof }, { status: 403 }),
  ]
  const client = await localClient(t, async () => responses.shift())
  for (const expected of [/401.*web_user_id/, /403.*绑定/, /403.*company:report:query/, /403.*拒绝本次报表访问/]) {
    const result = await client.callTool({ name: 'company_workforce_report', arguments: { __mateclaw_token__: oldWebProof } })
    assert.equal(result.isError, true)
    assert.match(result.content[0].text, expected)
    assert.equal(result.content[0].text.includes(oldWebProof), false)
    assert.equal(result.structuredContent, undefined)
  }
})

test('draft creation and confirmation use distinct endpoints and only forward the current signed proof', async t => {
  const confirmationProof = confirmed(draftId)
  const draft = { ...application, draftId, days: 0.5, expiresAt: '2026-12-02T10:00:00Z' }
  const record = { ...application, id: 12, days: 0.5, status: 'PENDING', approverName: '周岚' }
  const requests = []
  const client = await localClient(t, async (url, options) => {
    requests.push({ path: url.pathname, options })
    if (url.pathname.endsWith('/drafts')) return Response.json({ code: 200, data: { ...draft, internal: 'omitted' } })
    if (options.headers['X-MateClaw-Token'] !== confirmationProof) return new Response(null, { status: 403 })
    return Response.json({ code: 200, data: { ...record, internal: 'omitted' } })
  })
  const prepared = await client.callTool({ name: prepare, arguments: { ...application, __mateclaw_token__: employeeProof } })
  const result = JSON.parse(prepared.content[0].text)
  assert.deepEqual(result.draft, draft)
  assert.equal(result.confirmationMessage, '确认提交')
  assert.equal(result.confirmationPreview.ref, draftId)
  assert.equal(result.confirmationPreview.expiresAt, draft.expiresAt)
  assert.match(result.confirmationPreview.text, /2026-12-07 下午[\s\S]*0\.5 天[\s\S]*个人事务[\s\S]*请单独回复「确认提交」$/)
  assert.ok(!result.confirmationPreview.text.includes(draftId))
  assert.equal(requests.length, 1)
  assert.equal(requests[0].path, '/company/integration/dingtalk/leave/drafts')
  assert.equal(requests[0].options.method, 'POST')
  assert.equal(requests[0].options.headers['X-MateClaw-Token'], employeeProof)
  assert.deepEqual(JSON.parse(requests[0].options.body), application)

  const callConfirm = (proof, args = {}) => client.callTool({ name: confirm, arguments: { ...args, __mateclaw_token__: proof } })
  assert.equal((await callConfirm(employeeProof)).isError, true)
  assert.equal((await callConfirm(confirmationProof, { draftId: 'A00000000001' })).isError, true)
  assert.equal((await client.callTool({ name: prepare, arguments: { ...application, __mateclaw_token__: confirmationProof } })).isError, true)
  assert.equal(requests.length, 1)
  assert.deepEqual(JSON.parse((await callConfirm(confirmationProof)).content[0].text), { record })
  assert.deepEqual(JSON.parse((await callConfirm(confirmationProof, { draftId })).content[0].text), { record })
  for (const req of requests.slice(1)) {
    assert.equal(req.path, `/company/integration/dingtalk/leave/drafts/${draftId}/confirm`)
    assert.equal(req.options.method, 'POST')
    assert.equal(req.options.body, undefined)
  }
})

test('write tools reject caller identity overrides and do not retry an uncertain submission', async t => {
  let count = 0
  const client = await localClient(t, async () => {
    count++
    if (count === 1) return Response.json({ code: 409, msg: '年假可用额度不足' }, { status: 409 })
    if (count === 2) return Response.json({ code: 409, msg: managerProof }, { status: 409 })
    throw new Error('Request timed out')
  })
  for (const [tool, data] of [
    [prepare, { ...application, userId: 7 }], [prepare, { ...application, startPeriod: 'ANY' }],
    [confirm, { draftId, confirmed_action_ref: draftId }], [confirm, { draftId, reason: 'changed' }],
    [confirm, { draftId: '../other' }],
  ]) {
    const reply = await client.callTool({ name: tool, arguments: { ...data, __mateclaw_token__: employeeProof } })
    assert.equal(reply.isError, true)
  }
  assert.equal(count, 0)
  for (const expected of [/额度不足/, /未能完成/, /先查询本人的假单/]) {
    const reply = await client.callTool({ name: confirm, arguments: { draftId, __mateclaw_token__: confirmed(draftId) } })
    assert.equal(reply.isError, true)
    assert.match(reply.content[0].text, expected)
    assert.ok(!reply.content[0].text.includes(managerProof))
  }
  assert.equal(count, 3)
})

test('concurrent web and DingTalk requests forward only their own proof to the same read endpoint', async t => {
  const webProof = proofWith({ channel_type: 'web', web_user_id: 1, web_hr_conversation_id: 'web-hr-test' })
  const proofs = [employeeProof, managerProof, webProof]
  const client = await localClient(t, async (url, options) => {
    assert.equal(url.href, 'http://127.0.0.1:18081/company/integration/dingtalk/leave/mine')
    assert.equal(options.method, 'GET')
    assert.equal(options.redirect, 'error')
    const proof = options.headers['X-MateClaw-Token']
    assert.deepEqual(options.headers, { Accept: 'application/json', 'X-MateClaw-Token': proof })
    assert.ok(proofs.includes(proof))
    const id = (proofs.indexOf(proof) + 1) * 11
    return Response.json({ code: 200, data: [{ id, status: 'PENDING', unlisted: proof }] })
  })
  const replies = await Promise.all(proofs.map(p => client.callTool(withProof(p))))
  assert.deepEqual(replies.map(r => JSON.parse(r.content[0].text).records), [
    [{ id: 11, status: 'PENDING' }], [{ id: 22, status: 'PENDING' }], [{ id: 33, status: 'PENDING' }],
  ])
})

test('missing proofs and caller-selected identities or destinations make no request', async t => {
  let count = 0
  const client = await localClient(t, () => { count++; throw new Error() })
  for (const args of [
    {}, { __mateclaw_token__: 'not-a-jwt' }, { __mateclaw_user__: 'employee' },
    { __mateclaw_token__: employeeProof, userId: 1 }, { __mateclaw_token__: employeeProof, url: 'another-origin' },
  ]) {
    const reply = await client.callTool({ name, arguments: args })
    assert.equal(reply.isError, true)
    assert.ok(!reply.content[0].text.includes(employeeProof))
  }
  assert.equal(count, 0)
})

test('authentication, authorization and upstream errors do not disclose response bodies', async t => {
  const responses = [
    new Response(employeeProof, { status: 401 }), Response.json({ code: 403, msg: employeeProof }),
    new Response(employeeProof, { status: 502 }), Response.json({ code: 200, data: employeeProof }),
  ]
  const client = await localClient(t, () => responses.shift())
  for (const message of [/身份凭证/, /绑定/, /无法/, /格式异常/]) {
    const reply = await client.callTool(withProof(employeeProof))
    assert.equal(reply.isError, true)
    assert.match(reply.content[0].text, message)
    assert.ok(!reply.content[0].text.includes(employeeProof))
  }
})

test('new drafts, confirmation and personal records stay within the selected business and sender', async t => {
  const date = '2026-12-01'
  const review = {
    passed: true, policyTitle: '公司报销规定', policyVersion: 'V1',
    startDate: date, endDate: date, grade: '普通员工', homeProvince: '山西省', destinationProvince: '山西省',
    days: 1, dailyLimit: 80, maxAmount: 80, actualScope: 'IN_PROVINCE',
    checks: [{ code: 'SCOPE', passed: true, detail: '出差地点与申报类别一致' }],
  }
  const expiresAt = '2026-12-02T12:00:00Z'
  for (const [kind, id, fields, additions] of [
    ['overtime', 'B00000000001', { startAt: date + 'T18:00', endAt: date + 'T19:30', reason: '项目交付' }, { durationMinutes: 90 }],
    ['trip', 'C00000000001', { startDate: date, endDate: date, destination: '太原', reason: '拜访客户' }, {}],
    ['reimbursement', 'D00000000001', { tripId: 3, claimedScope: 'IN_PROVINCE', amount: 80 }, { destination: '太原', review }],
  ]) {
    const draft = { ...fields, ...additions, draftId: id, expiresAt }
    const record = { ...fields, ...additions, id: 9, status: 'PENDING', approverName: '周岚' }
    const calls = []
    const client = await localClient(t, async (url, options) => {
      calls.push(url.pathname)
      const root = '/company/integration/dingtalk/' + kind + '/'
      assert.equal(options.headers['X-MateClaw-Token'], url.pathname.endsWith('/confirm') ? confirmed(id) : employeeProof)
      assert.equal(options.redirect, 'error')
      if (url.pathname === root + 'drafts') {
        assert.equal(options.method, 'POST')
        assert.deepEqual(JSON.parse(options.body), fields)
        return Response.json({ code: 200, data: draft })
      }
      if (url.pathname === root + 'mine') {
        assert.equal(options.method, 'GET')
        return Response.json({ code: 200, data: [record] })
      }
      assert.equal(url.pathname, root + 'drafts/' + id + '/confirm')
      assert.equal(options.method, 'POST')
      assert.equal(options.body, undefined)
      return Response.json({ code: 200, data: kind === 'reimbursement' ? { submitted: true, record } : record })
    })
    const call = (name, args) => client.callTool({ name, arguments: { ...args, __mateclaw_token__: name.startsWith('confirm_') ? confirmed(id) : employeeProof } })
    assert.equal((await call('confirm_' + kind + '_request', { draftId: 'A00000000001' })).isError, true)
    assert.equal((await call('prepare_' + kind + '_request', { ...fields, userId: 2 })).isError, true)
    assert.equal(calls.length, 0)
    const prepared = await call('prepare_' + kind + '_request', fields)
    const data = JSON.parse(prepared.content[0].text)
    assert.deepEqual(data.draft, draft)
    assert.equal(data.confirmationMessage, '确认提交')
    assert.equal(data.confirmationPreview.ref, id)
    assert.equal(data.confirmationPreview.expiresAt, expiresAt)
    const text = data.confirmationPreview.text
    assert.ok(!text.includes(id))
    assert.match(text, /请单独回复「确认提交」$/)
    if (kind === 'overtime') assert.match(text, /18:00 至 .*19:30[\s\S]*90 分钟[\s\S]*项目交付/)
    if (kind === 'trip') assert.match(text, /出差日期：[\s\S]*太原[\s\S]*拜访客户/)
    if (kind === 'reimbursement') assert.match(text, /出差单 #3[\s\S]*省内差旅补助 80 元[\s\S]*80 元\/天[\s\S]*公司报销规定[\s\S]*出差地点与申报类别一致/)
    assert.deepEqual(JSON.parse((await call('confirm_' + kind + '_request', { draftId: id })).content[0].text), { record })
    assert.deepEqual(JSON.parse((await call('my_' + kind + '_records', {})).content[0].text), { records: [record] })
    assert.equal(calls.length, 3)
  }
})

test('a rejected review or changed policy cannot provide a confirmation or a filed expense', async t => {
  const failedReview = {
    passed: false, policyTitle: '公司报销规定', policyVersion: 'V1',
    checks: [{ code: 'SCOPE', passed: false, detail: '太原属于省内，本次申报为省外' }],
  }
  const changedReview = { ...failedReview, passed: true, policyVersion: 'V2',
    checks: [{ code: 'POLICY', passed: true, detail: '适用新版本制度' }] }
  const client = await localClient(t, async (url) => Response.json({
    code: 200, data: url.pathname.endsWith('/confirm') ? { submitted: false, review: changedReview } : { review: failedReview },
  }))
  for (const [name, args] of [
    ['prepare_reimbursement_request', { tripId: 5, claimedScope: 'OUT_OF_PROVINCE', amount: 90 }],
    ['confirm_reimbursement_request', { draftId: 'D00000000001' }],
  ]) {
    const proof = name.startsWith('confirm_') ? confirmed(args.draftId) : employeeProof
    const reply = await client.callTool({ name, arguments: { ...args, __mateclaw_token__: proof } })
    const data = JSON.parse(reply.content[0].text)
    assert.equal(data.submitted, false)
    assert.equal(data.record, undefined)
    assert.equal(data.confirmationMessage, undefined)
    assert.equal(data.reviewMessage, undefined)
    assert.deepEqual(data.review, name.startsWith('confirm') ? changedReview : failedReview)
    assert.match(data.nextStep, name.startsWith('confirm') ? /已变化/ : /未通过/)
  }
})

test('rejected reimbursement names the source on each supported check at preview and confirmation', async t => {
  const title = '差旅补助报销细则', version = '1.0'
  const scope = { title, version, article: '第三条', quote: '按常驻省份与目的地核定类别。' }
  const amount = { title, version, article: '第四条', quote: '金额不得超过日限额乘以天数。' }
  const review = { passed: false, policyTitle: title, policyVersion: version,
    policyText: scope.article + ' ' + scope.quote + '\n' + amount.article + ' ' + amount.quote,
    checks: [
      { code: 'TRIP', passed: true, detail: '本人出差单 5' },
      { code: 'SCOPE', passed: false, detail: '填报为省内，核定为省外', policyReference: scope },
      { code: 'AMOUNT', passed: false, detail: '申报 130 元，超过上限 120 元', policyReference: amount },
      { code: 'APPROVER', passed: false, detail: '请配置有效的直属审批人' },
    ] }
  const client = await localClient(t, async url => Response.json({
    code: 200, data: url.pathname.endsWith('/confirm') ? { submitted: false, review } : { review },
  }))
  for (const [name, args] of [
    ['prepare_reimbursement_request', { __mateclaw_token__: employeeProof, tripId: 5, claimedScope: 'IN_PROVINCE', amount: 130 }],
    ['confirm_reimbursement_request', { __mateclaw_token__: confirmed('D00000000001') }],
  ]) {
    const reply = await client.callTool({ name, arguments: args })
    const result = JSON.parse(reply.content[0].text)
    assert.deepEqual(result.review.checks, review.checks)
    assert.equal(result.reviewMessage, ['报销初审未通过', '通过 · 本人出差单 5',
      '未通过 · 填报为省内，核定为省外（依据《差旅补助报销细则》1.0 第三条）',
      '未通过 · 申报 130 元，超过上限 120 元（依据《差旅补助报销细则》1.0 第四条）',
      '未通过 · 请配置有效的直属审批人', '请按未通过项修改后重新生成草稿。'].join('\n'))
    assert.equal(result.confirmationPreview, undefined)
  }
})
