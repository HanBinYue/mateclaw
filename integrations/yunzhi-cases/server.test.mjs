import assert from 'node:assert/strict'
import test from 'node:test'
import { createCaseHandler } from './server.mjs'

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
