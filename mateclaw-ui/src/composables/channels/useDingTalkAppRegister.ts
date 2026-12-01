import { ref, onBeforeUnmount } from 'vue'
import { useI18n } from 'vue-i18n'
import { mcToast } from '@/composables/useMcToast'
import { channelApi } from '@/api'

export type DingTalkRegisterStatus = '' | 'waiting' | 'confirmed' | 'expired' | 'denied'

export interface DingTalkRegisterResult {
  clientId: string
  clientSecret: string
}

/**
 * 钉钉"一键应用注册"前端状态机：
 *  1. POST /dingtalk/register/begin → sessionId（后端起 worker，开始 5s 轮询 /poll）
 *  2. 立即触发一次 status 轮询，之后每 2s 轮询 → 拿到 qrcode_img 渲染 / confirmed 时回调
 *  3. 终态（confirmed / expired / denied）后停止轮询
 *
 * `loading` 状态从用户点击开始一直保持 true，直到 QR 真正可见才置 false ——
 * 期间的 UI 会显示 spinner 占位块，避免出现"按钮已恢复但 QR 还没来"的死页面错觉。
 */
export function useDingTalkAppRegister(onConfirmed: (r: DingTalkRegisterResult) => void) {
  const { t } = useI18n()
  const qrcodeUrl = ref('')
  const loading = ref(false)
  const status = ref<DingTalkRegisterStatus>('')

  let pollTimer: ReturnType<typeof setTimeout> | null = null
  let attempt = 0

  function stopPolling() {
    // A begin/status request can still resolve after switching to manual entry.
    attempt += 1
    loading.value = false
    if (pollTimer !== null) {
      clearTimeout(pollTimer)
      pollTimer = null
    }
  }

  function reset() {
    stopPolling()
    qrcodeUrl.value = ''
    status.value = ''
  }

  async function start() {
    reset()
    const currentAttempt = attempt
    loading.value = true

    let sessionId = ''
    try {
      const res: any = await channelApi.dingtalkRegisterBegin()
      if (currentAttempt !== attempt) return
      sessionId = res?.data?.session_id || res?.session_id || ''
      if (!sessionId) {
        loading.value = false
        mcToast.error(t('channels.dingtalkRegister.startFailed'))
        return
      }
      status.value = 'waiting'
    } catch {
      if (currentAttempt !== attempt) return
      loading.value = false
      mcToast.error(t('channels.dingtalkRegister.startFailed'))
      return
    }

    // Poll serially so a delayed response cannot race a newer status.
    const pollOnce = async () => {
      try {
        const res: any = await channelApi.dingtalkRegisterStatus(sessionId)
        if (currentAttempt !== attempt) return
        const data = res?.data || res || {}
        const s = (data.status as DingTalkRegisterStatus) || 'waiting'

        const img = data.qrcode_img || data.qrcode_url
        if (img && qrcodeUrl.value !== img) {
          qrcodeUrl.value = img
          loading.value = false   // QR is now visible, button can recover
        }
        status.value = s

        if (s === 'confirmed') {
          stopPolling()
          const clientId = data.client_id || ''
          const clientSecret = data.client_secret || ''
          if (clientId && clientSecret) {
            onConfirmed({ clientId, clientSecret })
            mcToast.success(t('channels.dingtalkRegister.confirmed'))
          }
          return
        }

        if (s === 'expired') {
          stopPolling()
          mcToast.warning(t('channels.dingtalkRegister.expired'))
        } else if (s === 'denied') {
          stopPolling()
          mcToast.warning(t('channels.dingtalkRegister.denied'))
        }
      } catch {
        // Silent — transient network errors should not abort the loop.
      }
      if (currentAttempt === attempt) {
        pollTimer = setTimeout(pollOnce, 2000)
      }
    }

    // The first status can already contain the QR code or a terminal result.
    await pollOnce()
  }

  onBeforeUnmount(stopPolling)

  return { qrcodeUrl, loading, status, start, reset, stopPolling }
}
