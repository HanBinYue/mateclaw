// @vitest-environment happy-dom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'

const streamMock = vi.hoisted(() => {
  const handlers = new Map<string, Set<(data?: any) => void>>()
  return {
    handlers,
    connect: vi.fn().mockResolvedValue(undefined),
    disconnect: vi.fn(),
    resetDedup: vi.fn(),
    on: vi.fn((event: string, handler: (data?: any) => void) => {
      const listeners = handlers.get(event) ?? new Set()
      listeners.add(handler)
      handlers.set(event, listeners)
      return () => listeners.delete(handler)
    }),
  }
})

vi.mock('../useStream', () => ({
  useStream: () => streamMock,
}))

import { useChat } from '../useChat'
import { http } from '@/api'

describe('useChat stop fallback', () => {
  beforeEach(() => {
    vi.useFakeTimers()
    vi.clearAllMocks()
    streamMock.handlers.clear()
    setActivePinia(createPinia())
    localStorage.clear()
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue({ ok: true }))
  })

  afterEach(() => {
    vi.restoreAllMocks()
    vi.unstubAllGlobals()
    vi.useRealTimers()
  })

  it('waits for the displayed draft receipt before sending a fast business confirmation', async () => {
    const chat = useChat({ baseUrl: '' })
    const options = { conversationId: 'conv-hr', agentId: '1' }
    const text = '出差草稿\n请单独回复「确认提交」'
    let delivered!: () => void
    const post = vi.spyOn(http, 'post').mockImplementationOnce(() => new Promise(resolve => {
      delivered = () => resolve({ data: { code: 200 } })
    }))
    await chat.sendMessage('预览出差申请', options)
    streamMock.handlers.get('content_delta')!.forEach(handle => handle({ delta: text }))
    streamMock.handlers.get('private_draft_preview')!.forEach(handle => handle({
      conversationId: options.conversationId, originMessageId: '9007199254740993', receipt: 'test-receipt', text,
    }))
    streamMock.handlers.get('done')!.forEach(handle => handle({ ...options, status: 'completed' }))
    expect(post).not.toHaveBeenCalled()
    const preview = chat.messages.value.at(-1)!.privateDraftPreview!
    const acknowledgement = preview.acknowledge()
    expect(post).toHaveBeenCalledWith('/chat/conv-hr/draft-receipt',
      { originMessageId: '9007199254740993', receipt: 'test-receipt' })
    const confirm = chat.sendMessage('确认提交', options)
    expect(streamMock.connect).toHaveBeenCalledTimes(1)
    delivered()
    await Promise.all([acknowledgement, confirm])
    expect(streamMock.connect).toHaveBeenCalledTimes(2)
  })

  it('sends the exact displayed receipt on a button confirmation and rejects a stale receipt', async () => {
    const chat = useChat({ baseUrl: '' })
    const options = { conversationId: 'conv-hr', agentId: '1' }
    const proof = { originMessageId: '9007199254740993', receipt: 'receipt-for-this-draft' }
    const text = '审批草稿'
    vi.spyOn(http, 'post').mockResolvedValue({ data: { code: 200 } })
    await chat.sendMessage('查看审批草稿', options)
    streamMock.handlers.get('content_delta')!.forEach(handle => handle({ delta: text }))
    streamMock.handlers.get('private_draft_preview')!.forEach(handle => handle({
      ...options, ...proof, text, confirmationMessage: '确认审批', expiresAt: new Date(Date.now() + 60000).toISOString(),
    }))
    streamMock.handlers.get('done')!.forEach(handle => handle({ ...options, status: 'completed' }))
    await chat.messages.value.at(-1)!.privateDraftPreview!.acknowledge()
    await expect(chat.sendMessage('确认审批', { ...options, draftConfirmation: { ...proof, receipt: 'stale' } })).rejects.toThrow()
    expect(streamMock.connect).toHaveBeenCalledTimes(1)
    await chat.sendMessage('确认审批', { ...options, draftConfirmation: proof })
    expect(streamMock.connect).toHaveBeenLastCalledWith(expect.objectContaining({ message: '确认审批', draftConfirmation: proof }))
  })

  it('preserves incomplete finish metadata live and reports incomplete to title consumers', async () => {
    const onStreamEnd = vi.fn()
    const chat = useChat({ baseUrl: '', onStreamEnd })
    await chat.sendMessage('explain', { conversationId: 'conv-limited', agentId: 'agent-1' })
    streamMock.handlers.get('content_delta')?.forEach(handler => handler({ delta: 'partial answer' }))
    streamMock.handlers.get('finish_reason')?.forEach(handler => handler({ reason: 'incomplete' }))
    streamMock.handlers.get('done')?.forEach(handler => handler({ status: 'completed', conversationId: 'conv-limited' }))
    expect(chat.messages.value.at(-1)?.metadata?.finishReason).toBe('incomplete')
    expect(onStreamEnd).toHaveBeenCalledWith(expect.objectContaining({ reason: 'incomplete' }))
  })

  it('recovers incomplete metadata from done when the live finish event was missed', async () => {
    const onStreamEnd = vi.fn()
    const chat = useChat({ baseUrl: '', onStreamEnd })
    await chat.sendMessage('explain', { conversationId: 'conv-limited', agentId: 'agent-1' })
    streamMock.handlers.get('done')?.forEach(handler => handler({ status: 'completed', conversationId: 'conv-limited', finishReason: 'incomplete' }))
    expect(chat.messages.value.at(-1)?.metadata?.finishReason).toBe('incomplete')
    expect(onStreamEnd).toHaveBeenCalledWith(expect.objectContaining({ reason: 'incomplete' }))
  })

  it('keeps explicit stop ahead of incomplete metadata', async () => {
    const onStreamEnd = vi.fn()
    const chat = useChat({ baseUrl: '', onStreamEnd })
    await chat.sendMessage('explain', { conversationId: 'conv-limited', agentId: 'agent-1' })
    streamMock.handlers.get('done')?.forEach(handler => handler({ status: 'stopped', conversationId: 'conv-limited', finishReason: 'incomplete' }))
    expect(onStreamEnd).toHaveBeenCalledWith(expect.objectContaining({ reason: 'stopped' }))
  })

  it('leaves interrupting and freezes running segments when done never arrives', async () => {
    const onStreamEnd = vi.fn()
    const chat = useChat({ baseUrl: '', onStreamEnd })

    await chat.sendMessage('run a long task', {
      conversationId: 'conv-stop-fallback',
      agentId: 'agent-1',
    })

    streamMock.handlers.get('thinking_delta')?.forEach(handler => handler({ delta: 'working' }))
    expect(chat.isGenerating.value).toBe(true)

    chat.stopGeneration()
    expect(chat.streamPhase.value).toBe('interrupting')

    await vi.advanceTimersByTimeAsync(3000)

    expect(chat.streamPhase.value).toBe('stopped')
    expect(chat.isGenerating.value).toBe(false)
    expect(chat.messages.value.at(-1)?.status).toBe('stopped')
    expect((chat.messages.value.at(-1)?.metadata as any)?.segments?.[0]).toMatchObject({
      status: 'completed',
      thinkingText: 'working',
    })
    expect(streamMock.disconnect).toHaveBeenCalled()
    expect(onStreamEnd).toHaveBeenCalledWith({
      conversationId: 'conv-stop-fallback',
      reason: 'stopped',
    })
  })
})
