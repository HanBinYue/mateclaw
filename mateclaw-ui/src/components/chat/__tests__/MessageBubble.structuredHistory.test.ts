import { createApp, defineComponent, h, reactive, nextTick } from 'vue'
import { createI18n } from 'vue-i18n'
import { createPinia } from 'pinia'
import { afterEach, describe, expect, it, vi } from 'vitest'
import type { Message } from '@/types'

vi.mock('/logo/mateclaw_logo_s.png', () => ({ default: '/logo/mateclaw_logo_s.png' }))
vi.mock('@/composables/useAuthenticatedAttachment', () => ({
  useAuthenticatedAttachment: () => ({
    blobUrls: {},
    loadAllImages: vi.fn(),
    loadAllVideos: vi.fn(),
    loadAllAudios: vi.fn(),
    loadAllModels: vi.fn(),
    downloadFile: vi.fn(),
    openImage: vi.fn(),
    getDisplayUrl: vi.fn((url: string) => url),
    revokeAll: vi.fn(),
  }),
}))
vi.mock('@/composables/useMcToast', () => ({
  mcToast: { success: vi.fn(), error: vi.fn(), warning: vi.fn(), info: vi.fn() },
}))
vi.mock('@/composables/useToolLabel', () => ({
  useToolLabel: () => ({ getToolLabel: (name: string) => name }),
}))
vi.mock('@/api', () => ({ http: { get: vi.fn(), post: vi.fn() }, fetchAuthenticatedBlob: vi.fn() }))
vi.mock('@/utils/clipboard', () => ({ copyToClipboard: vi.fn() }))
vi.mock('@/utils/generatedFileLinks', () => ({
  buildGeneratedFileNameMap: vi.fn(() => new Map()),
  linkifyGeneratedFileUrls: vi.fn((content: string) => content),
}))
vi.mock('@/utils/lazyModelViewer', () => ({ ensureModelViewer: vi.fn() }))
vi.mock('../preview/previewKind', () => ({ previewKindOf: vi.fn(() => null) }))
vi.mock('../preview/previewBus', () => ({ openFilePreview: vi.fn() }))
vi.mock('@/components/goal/GoalAvatarRing.vue', () => ({
  default: defineComponent({ setup: (_, { slots }) => () => h('div', slots.default?.()) }),
}))
vi.mock('../ThinkingSegment.vue', () => ({
  default: defineComponent({ props: ['segment'], setup: props => () => h('div', props.segment.thinkingText) }),
}))
vi.mock('../PlanStepsPanel.vue', () => ({ default: defineComponent({ setup: () => () => null }) }))
vi.mock('../TypingCursor.vue', () => ({ default: defineComponent({ setup: () => () => null }) }))
vi.mock('../UserMessageContent.vue', () => ({
  default: defineComponent({ props: ['content'], setup: props => () => h('div', props.content) }),
}))

import MessageBubble from '../MessageBubble.vue'
import { http, fetchAuthenticatedBlob } from '@/api'
import { mcToast } from '@/composables/useMcToast'

const apps: Array<ReturnType<typeof createApp>> = []

function mountMessage(message: Message, locale = 'zh-CN', options = {}) {
  const host = document.createElement('div')
  document.body.appendChild(host)
  const app = createApp(MessageBubble, { message, ...options })
  app.use(createPinia())
  for (const name of ['el-icon', 'el-popover', 'model-viewer']) app.component(name, { template: '<span><slot /></span>' })
  app.use(createI18n({
    legacy: false,
    missingWarn: false,
    fallbackWarn: false,
    locale,
    messages: {
      'zh-CN': {
        chat: {
          stopped: '已被用户手动中止',
          interrupted: '已中断并继续处理下一条消息',
        },
      },
      en: {
        chat: {
          stopped: 'Stopped manually by user',
          interrupted: 'Interrupted and continued with the next message',
        },
      },
    },
  }))
  app.mount(host)
  apps.push(app)
  return host
}

afterEach(() => {
  apps.splice(0).forEach(app => app.unmount())
  document.body.innerHTML = ''
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
  vi.clearAllMocks()
})

it('acknowledges a private draft only when its exact plain text is displayed in a visible tab', async () => {
  let hidden = true
  vi.spyOn(document, 'hidden', 'get').mockImplementation(() => hidden)
  const text = '出差草稿\n事由：核对 <甲组> 行程\n请单独回复「确认提交」'
  const acknowledge = vi.fn().mockResolvedValue(undefined)
  const host = mountMessage({
    id: 'draft', role: 'assistant', conversationId: 'mine', status: 'completed', content: text,
    contentParts: [{ type: 'text', text }], privateDraftPreview: { text, acknowledge },
  })
  await nextTick()
  expect(host.querySelector('.draft-summary')?.textContent).toBe(text)
  expect(acknowledge).not.toHaveBeenCalled()
  hidden = false
  document.dispatchEvent(new Event('visibilitychange'))
  await nextTick()
  expect(acknowledge).toHaveBeenCalledOnce()
})

describe('structured tool history', () => {
  it('previews the chosen rejection with the required comment before any final confirmation', async () => {
    const onWorkflow = vi.fn()
    const task = { label: '案件 1', target: { system: 'yunzhi', taskId: 't-1', processInstanceId: 'p-1' },
      decisions: ['agree', 'refuse'], commentRequired: true, commentMaxLength: 1000 }
    const structuredContent = { approvalTaskSource: 'yunzhi', mateclawUi: { version: 1, blocks: [
      { type: 'approval-tasks', data: { items: [task] } },
    ] } }
    const host = mountMessage({ id: 'reply', conversationId: 'mine', role: 'assistant', content: '查询完成',
      contentParts: [], status: 'completed', metadata: { toolCalls: [
        { name: 'my_case_tasks', status: 'completed', success: true, structuredContent },
      ] } }, 'zh-CN', { isLast: true, onWorkflow })
    const buttons = host.querySelectorAll<HTMLButtonElement>('.approval-tasks button')
    expect(buttons).toHaveLength(2)
    buttons[1].click()
    await nextTick()
    expect(onWorkflow).not.toHaveBeenCalled()
    expect(host.querySelector<HTMLButtonElement>('.workflow-form button')!.disabled).toBe(true)
    const comment = host.querySelector('textarea')!
    comment.value = '退回补充资料'
    comment.dispatchEvent(new Event('input'))
    await nextTick()
    host.querySelector('form')!.dispatchEvent(new Event('submit', { cancelable: true }))
    expect(onWorkflow).toHaveBeenCalledWith({ kind: 'prepare', message: expect.stringContaining('任务 ID t-1，流程实例 ID p-1）准备驳回审批草稿，审批意见为"退回补充资料"') })
  })
  it.each(['segments', 'toolCalls'])('renders saved %s data as the same visible table', (source) => {
    const structuredContent = { mateclawUi: { version: 1, blocks: [{ type: 'table', data: { columns: [{ key: 'a', label: 'A' }], rows: [{ a: 'Saved result' }] } }] } }
    const metadata = source === 'segments'
      ? { segments: [{ id: 'tool', type: 'tool_call', status: 'completed', toolName: 'search', structuredContent }] }
      : { toolCalls: [{ name: 'search', status: 'completed', success: true, structuredContent }] }
    const host = mountMessage({ id: 'saved', conversationId: 'conv', role: 'assistant', content: '', contentParts: [], status: 'completed', metadata } as Message)
    expect(host.querySelector('td')?.textContent).toBe('Saved result')
    expect(host.querySelector('.seg-tool__body')).toBeNull()
    expect(host.querySelector('.seg-tool .tool-result-view')).toBeNull()
    expect(host.querySelector('.answer-tool-results td')?.textContent).toBe('Saved result')
  })
})

const richResult = { mateclawUi: { version: 1, blocks: [{ type: 'table', data: {
  columns: [{ key: 'a', label: 'A' }], rows: [{ a: 'Quarterly sales' }],
} }] } }
const successfulTool = (id: string) => ({ id, toolCallId: id, type: 'tool_call', status: 'completed',
  toolName: 'sales', toolSuccess: true, structuredContent: richResult })
const answerMessage = (status = 'completed', metadata: unknown = {}) => ({
  id: 'answer', conversationId: 'conv', role: 'assistant', content: 'Sales grew 50%',
  contentParts: [], status, metadata,
}) as Message

it('shows one native detail table when Markdown repeats all its rows, including after reload', async () => {
  const structuredContent = { mateclawUi: { version: 1, blocks: [{ type: 'table', data: {
    columns: [{ key: 'name', label: '名称' }, { key: 'date', label: '起诉或被诉/申请或被申请时间' }],
    rows: [{ name: '示例甲', date: '2026-12-07' }, { name: '示例乙', date: '' }],
  } }] } }
  const md = '共 2 件。\n\n| # | 名称 | 起诉/被诉时间 |\n|---|---|---|\n|1|示例甲|2026-12-07|\n|2|示例乙|（空）|'
  const extra = '\n\n| 名称 | 小计 |\n|---|---|\n|示例甲|1|'
  const linked = md.replace('示例甲', '[示例甲](https://example.com)')
  const source = { segments: [{ ...successfulTool('details'), structuredContent },
    { id: 'text', type: 'content', status: 'completed', text: md + extra + '\n\n' + linked }] }
  const check = (host: HTMLElement) => {
    expect(host.querySelectorAll('.answer-tool-results table')).toHaveLength(1)
    expect(host.querySelectorAll('[data-quote-answer] table[data-tool-table-copy]')).toHaveLength(1)
    expect(host.querySelector('[data-quote-answer] table[data-tool-table-copy] tbody')?.textContent).toContain('（空）')
    expect(host.querySelectorAll('[data-quote-answer] table:not([data-tool-table-copy])')).toHaveLength(2)
    expect(host.querySelector('[data-quote-answer] p')?.textContent).toBe('共 2 件。')
    expect(host.querySelector('[data-quote-answer] table:not([data-tool-table-copy]) a')).toBeTruthy()
  }
  const live = reactive(answerMessage('generating', source))
  const host = mountMessage(live)
  expect(host.querySelector('[data-tool-table-copy]')).toBeNull()
  live.status = 'completed'
  await nextTick()
  check(host)
  check(mountMessage(answerMessage('completed', JSON.stringify(source))))
})

it.each(['generating', 'completed'])('opens and zooms the browser screenshot on a %s reply with the action log collapsed', async (status) => {
  const metadata = {
    segments: [successfulTool('browser'), { id: 'text', type: 'content', status: 'completed', text: 'Done' }],
    browserActions: [{ action: 'screenshot', success: true, screenshot: 'cGl4ZWxz', durationMs: 0, timestamp: 1 }],
  }
  const host = mountMessage(answerMessage(status, status === 'completed' ? JSON.stringify(metadata) : metadata))
  const src = 'data:image/png;base64,cGl4ZWxz'
  expect(host.querySelector('.bt-screenshot img')?.getAttribute('src')).toBe(src)
  host.querySelector<HTMLButtonElement>('.bt-screenshot button')!.click()
  await nextTick()

  const viewer = document.body.querySelector<HTMLElement>('.el-image-viewer__wrapper')!
  const original = viewer.querySelector('img')!
  expect(original.getAttribute('src')).toBe(src)
  original.dispatchEvent(new Event('load'))
  const initialTransform = original.style.transform
  viewer.dispatchEvent(new WheelEvent('wheel', { deltaY: -100 }))
  await nextTick()
  expect(original.style.transform).not.toBe(initialTransform)

  document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', code: 'Escape' }))
  await nextTick()
  expect(document.body.querySelector('.el-image-viewer__wrapper')).toBeNull()
  expect(host.querySelector('.bt-actions')).toBeNull()
})

const weatherResult = {
  success: true,
  result: { city: '广州', weather: '阵雨', temperature: 28, humidity: 85 },
  error: null,
}

it('does not append ordinary MCP JSON when a live turn completes, while retaining tool details', async () => {
  const result = JSON.stringify(weatherResult)
  const tool = { ...successfulTool('weather'), toolName: 'get_weather',
    toolResult: result, structuredContent: weatherResult }
  const message = reactive(answerMessage('generating', { segments: [tool,
    { id: 'text', type: 'content', status: 'running', text: '广州有阵雨，28°C。' }],
  }))
  const host = mountMessage(message)
  message.status = 'completed'
  await nextTick()
  expect(host.querySelector('.segments-view')?.textContent).toContain('广州有阵雨，28°C。')
  expect(host.querySelector('.answer-tool-results')).toBeNull()
  host.querySelector<HTMLElement>('.seg-tool__header')!.click()
  await nextTick()
  expect(host.querySelector('.seg-tool pre')?.textContent).toBe(result)
})

it.each(['segments', 'toolCalls'])('does not append ordinary MCP JSON from saved %s alongside rich output', (source) => {
  const metadata = source === 'segments'
    ? { segments: [{ ...successfulTool('weather'), structuredContent: weatherResult }, successfulTool('rich')] }
    : { toolCalls: [
      { name: 'get_weather', toolCallId: 'weather', status: 'completed', success: true, structuredContent: weatherResult },
      { name: 'sales', toolCallId: 'rich', status: 'completed', success: true, structuredContent: richResult },
    ] }
  const host = mountMessage(answerMessage('completed', JSON.stringify(metadata)))
  expect(host.querySelectorAll('.answer-tool-results .tool-result-view')).toHaveLength(1)
  expect(host.querySelector('.answer-tool-results td')?.textContent).toBe('Quarterly sales')
  expect(host.querySelector('.answer-tool-results pre')).toBeNull()
})

it('shows rich results once after the final content when a live turn completes', async () => {
  const message = reactive(answerMessage('generating', { segments: [successfulTool('a'),
    { id: 'text', type: 'content', status: 'running', text: 'Sales grew 50%' }],
    toolCalls: [{ name: 'sales', toolCallId: 'a', status: 'completed', structuredContent: richResult }],
  }))
  const host = mountMessage(message)
  expect(host.querySelector('.tool-result-view')).toBeNull()
  message.status = 'completed'
  await nextTick()
  expect(host.querySelectorAll('.tool-result-view')).toHaveLength(1)
  const results = host.querySelector('.answer-tool-results')!
  const timeline = host.querySelector('.segments-view')!
  expect(timeline.textContent).toContain('Sales grew 50%')
  expect(timeline.compareDocumentPosition(results) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy()
  expect(host.querySelector('.seg-tool .tool-result-view')).toBeNull()
})

it.each(['completed', 'stopped', 'interrupted', 'failed'])('retains successful output for %s turns', (status) => {
  const metadata = { segments: [successfulTool('a'),
    { ...successfulTool('b'), status: 'error', toolSuccess: false },
    { ...successfulTool('c'), status: 'running' }],
  }
  const host = mountMessage(answerMessage(status, JSON.stringify(metadata)))
  expect(host.querySelectorAll('.answer-tool-results table')).toHaveLength(1)
})

it('deduplicates repeated IDs but preserves separate calls of the same tool', () => {
  const host = mountMessage(answerMessage('completed', { segments: [
    successfulTool('a'), successfulTool('a'), successfulTool('b'),
  ] }))
  expect(host.querySelectorAll('.answer-tool-results table')).toHaveLength(2)
})

it('does not promote unfinished or failed legacy toolCalls to successful results', () => {
  const host = mountMessage(answerMessage('stopped', { toolCalls: [
    { name: 'running', status: 'running', structuredContent: richResult },
    { name: 'approval', status: 'awaiting_approval', structuredContent: richResult },
    { name: 'failed', status: 'completed', success: false, structuredContent: richResult },
    { name: 'done', status: 'completed', success: true, structuredContent: richResult },
  ] }))
  expect(host.querySelectorAll('.answer-tool-results table')).toHaveLength(1)
})
