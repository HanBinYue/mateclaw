import { randomBytes } from 'node:crypto'
import { pathToFileURL } from 'node:url'
import { importSPKI, jwtVerify } from 'jose'
import { Server } from '@modelcontextprotocol/sdk/server/index.js'
import { StdioServerTransport } from '@modelcontextprotocol/sdk/server/stdio.js'
import { CallToolRequestSchema, ListToolsRequestSchema } from '@modelcontextprotocol/sdk/types.js'
import { createClient } from './client.mjs'
import { flowTools, runFlow, commitFlow } from './flow.mjs'
import { caseLedgers, recordTools, runRecords } from './records.mjs'

const confirms = new Map([
  ['confirm_case_submission', { prepare: 'prepare_case_submission', reply: '确认提交' }],
  ['confirm_case_approval', { prepare: 'prepare_case_approval', reply: '确认审批' }],
])
const confirmTools = [...confirms].map(([name, { reply }]) => ({
  name, description: '本人在同一网页对话核对完整草稿并单独回复“' + reply + '”后办理该笔操作。',
  inputSchema: { type: 'object', properties: {}, additionalProperties: false },
}))
const tools = [...flowTools, ...confirmTools, ...recordTools]
const json = value => ({ content: [{ type: 'text', text: JSON.stringify(value) }] })

function identityVerifier(env) {
  let key
  return async token => {
    try {
      if (!key) key = await importSPKI(env.MATECLAW_PUBLIC_KEY_PEM, 'RS256')
      const { payload } = await jwtVerify(token, key, { algorithms: ['RS256'], audience: 'yunzhi-cases',
        issuer: env.MATECLAW_ISSUER || 'mateclaw', requiredClaims: ['exp', 'iat', 'jti', 'sub'] })
      if (payload.channel_type === 'web' && payload.trust === 'authenticated' &&
          typeof env.MATECLAW_WEB_USER_ID === 'string' && /^\d+$/.test(env.MATECLAW_WEB_USER_ID) &&
          payload.web_user_id === env.MATECLAW_WEB_USER_ID && payload.sub === payload.web_user_id &&
          typeof payload.web_hr_conversation_id === 'string' && payload.web_hr_conversation_id.length > 0) {
        return { conversation: payload.web_hr_conversation_id, reference: payload.confirmed_action_ref }
      }
    } catch { /* A direct tool test or unauthenticated turn lacks the signed web identity. */ }
    throw new Error('请用已配置的 MateClaw admin 在案件助手的新网页对话中办理。')
  }
}

export function createCaseHandler({ identify, openClient, readFlow = runFlow, writeFlow = commitFlow }) {
  const drafts = new Map()
  return async function handle(name, input = {}, signal) {
    let ctx
    try {
      const { __mateclaw_token__: token, ...args } = input
      const { conversation, reference } = await identify(token)
      if (!tools.some(tool => tool.name === name)) throw new Error('未知案件工具。')
      for (const [key,draft] of drafts) if (draft.until <= Date.now()) drafts.delete(key)
      ctx = openClient(signal)
      if (confirms.has(name)) {
        const draft = drafts.get(conversation)
        if (Object.keys(args).length || !reference || draft?.id !== reference || draft.prepare !== confirms.get(name).prepare) {
          throw new Error('请先核对本对话中最新的草稿，再单独回复相应确认口令。')
        }
        // Consume synchronously before the first network await, including uncertain outcomes.
        drafts.delete(conversation)
        try { return json(await writeFlow(ctx, draft.prepare, draft.command)) }
        catch (error) { throw new Error(error.message + ' 请先在云智核对申请、已办或台账，确认写入结果后再办理。') }
      }
      if (recordTools.some(tool => tool.name === name)) return await runRecords(ctx, name, args)
      const result = await readFlow(ctx, name, args)
      if (name === 'my_case_tasks') {
        const { approvalItems: items, ...page } = result
        const response = json(page)
        if (items?.length) response.structuredContent = { mateclawUi: {
          version: 1, blocks: [{ type: 'approval-tasks', data: { items } }],
        } }
        return response
      }
      if (!Object.hasOwn(result, 'command')) return json(result)
      const pair = [...confirms.values()].find(value => value.prepare === name)
      if (!pair || typeof result.previewText !== 'string' || !result.previewText.trim() || result.previewText.length > 15500) {
        throw new Error('草稿不完整或过长，请调整填报内容后重新生成。')
      }
      const id = randomBytes(6).toString('hex').toUpperCase()
      const until = Date.now() + 10 * 60_000
      const expiresAt = new Date(until).toISOString()
      drafts.set(conversation, { prepare: name, command: result.command, id, until })
      return json({ draft: { draftId: id, expiresAt }, confirmationMessage: pair.reply,
        confirmationPreview: { ref: id, expiresAt, text: result.previewText.trim() + '\n请单独回复「' + pair.reply + '」' } })
    } catch (error) {
      return { isError: true, content: [{ type: 'text', text: error.message || '云智案件工具未完成操作。' }] }
    } finally { ctx?.close() }
  }
}

async function main(env) {
  if (process.argv.includes('--probe')) {
    const ctx = createClient(env)
    try {
      const form = await runFlow(ctx, 'case_form', {})
      if (!Array.isArray(form.fields)) throw new Error('云智预检未取得表单响应。')
      console.log('当前发布模型：' + form.name + '；发起表单字段 ' + form.fields.length + ' 个。')
      for (const [key, ledger] of Object.entries(caseLedgers)) {
        try {
          const rows = await runRecords(ctx, 'case_records', { ledger: key, page: 1, pageSize: 1 })
          const summary = JSON.parse(rows.content[0].text)
          console.log(ledger.title + '首页读取成功，当前账号可见 ' + summary['符合条件总件数'] + ' 件。')
        } catch (error) {
          console.error(ledger.title + '读取失败：' + error.message)
          process.exitCode = 1
        }
      }
      if (form.restrictions?.length) {
        console.log('当前模型存在以下填报条件：' + form.restrictions.join(' '))
        process.exitCode ||= 2
      }
    } finally { ctx.close() }
    return
  }
  const server = new Server({ name: 'yunzhi-cases', version: '1.0.0' }, { capabilities: { tools: {} } })
  const handle = createCaseHandler({ identify: identityVerifier(env), openClient: signal => createClient(env,signal) })
  server.setRequestHandler(ListToolsRequestSchema, async () => ({ tools }))
  server.setRequestHandler(CallToolRequestSchema, (request, extra) => handle(request.params.name,request.params.arguments,extra.signal))
  await server.connect(new StdioServerTransport())
}
if (process.argv[1] && pathToFileURL(process.argv[1]).href === import.meta.url) {
  main(process.env).catch(error => { console.error(error.message); process.exitCode = 1 })
}
