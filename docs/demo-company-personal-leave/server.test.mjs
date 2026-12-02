import assert from 'node:assert/strict'
import test from 'node:test'
import { fileURLToPath } from 'node:url'
import { Client } from '@modelcontextprotocol/sdk/client/index.js'
import { StdioClientTransport } from '@modelcontextprotocol/sdk/client/stdio.js'
import { InMemoryTransport } from '@modelcontextprotocol/sdk/inMemory.js'
import { createServer } from './server.mjs'

const name = 'my_leave_records'
const employeeProof = 'test.employee.proof'
const managerProof = 'test.manager.proof'
const withProof = proof => ({ name, arguments: { __mateclaw_token__: proof } })

async function localClient(t, request) {
  const [clientSide, serverSide] = InMemoryTransport.createLinkedPair()
  const client = new Client({ name: 'test', version: '1' })
  await createServer({ request }).connect(serverSide)
  t.after(() => client.close())
  await client.connect(clientSide)
  return client
}

test('stdio service exposes only a read-only tool and needs no credential to initialize', async t => {
  const client = new Client({ name: 'test', version: '1' })
  await client.connect(new StdioClientTransport({
    command: process.execPath,
    args: [fileURLToPath(new URL('./server.mjs', import.meta.url))],
  }))
  t.after(() => client.close())
  const { tools } = await client.listTools()
  assert.deepEqual(tools.map(tool => tool.name), [name])
  assert.equal(tools[0].annotations.readOnlyHint, true)
  assert.equal((await client.callTool({ name, arguments: {} })).isError, true)
})

test('each concurrent request sends only its own proof to the fixed read-only endpoint', async t => {
  const client = await localClient(t, async (url, options) => {
    assert.equal(url.href, 'http://127.0.0.1:18081/company/integration/dingtalk/leave/mine')
    assert.equal(options.method, 'GET')
    assert.equal(options.redirect, 'error')
    const proof = options.headers['X-MateClaw-Token']
    assert.deepEqual(options.headers, { Accept: 'application/json', 'X-MateClaw-Token': proof })
    assert.ok([employeeProof, managerProof].includes(proof))
    const id = proof === employeeProof ? 11 : 22
    return Response.json({ code: 200, data: [{ id, status: 'PENDING', unlisted: proof }] })
  })
  const replies = await Promise.all([employeeProof, managerProof].map(p => client.callTool(withProof(p))))
  assert.deepEqual(replies.map(r => JSON.parse(r.content[0].text).records), [
    [{ id: 11, status: 'PENDING' }], [{ id: 22, status: 'PENDING' }],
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
