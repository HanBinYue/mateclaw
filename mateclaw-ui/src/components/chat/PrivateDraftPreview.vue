<template>
  <div ref="summary" class="draft-summary" data-quote-answer>{{ preview.text }}</div>
  <p v-if="failed" role="status">{{ $t('chat.draftReceiptFailed') }}</p>
  <template v-if="active && preview.action && !failed">
    <p v-if="expired" role="status">{{ $t('chat.workflow.expired') }}</p>
    <form v-else-if="editing" class="workflow-form" @submit.prevent="revise">
      <label>{{ $t(approval ? 'chat.workflow.editOpinion' : 'chat.workflow.editDraft') }}
        <textarea ref="editor" v-model="change" required rows="2" maxlength="4000" />
      </label>
      <div class="workflow-actions">
        <button type="submit" :disabled="!change.trim() || !ready">{{ $t('chat.workflow.newPreview') }}</button>
        <button type="button" @click="editing = false">{{ $t('common.cancel') }}</button>
      </div>
    </form>
    <div v-else class="workflow-actions">
      <button type="button" class="workflow-primary" :disabled="!ready" @click="$emit('workflow', { kind: 'confirm' })">
        {{ $t(approval ? 'chat.workflow.confirmApproval' : 'chat.workflow.confirmSubmission') }}
      </button>
      <button type="button" :disabled="!ready" @click="edit">{{ $t(approval ? 'chat.workflow.editOpinion' : 'chat.workflow.editDraft') }}</button>
    </div>
  </template>
</template>

<script setup lang="ts">
import { computed, nextTick, onMounted, onBeforeUnmount, ref, watch, watchPostEffect } from 'vue'
import type { Message, WorkflowAction } from '@/types'

const props = defineProps<{ preview: NonNullable<Message['privateDraftPreview']>; active?: boolean }>()
const emit = defineEmits<{ workflow: [action: WorkflowAction] }>()
const ready = ref(false)
const expired = ref(false)
const editing = ref(false)
const change = ref('')
const editor = ref<HTMLTextAreaElement>()
const approval = computed(() => props.preview.action?.confirmationMessage === '确认审批')
watch(() => props.preview.action, (action, _, cleanup) => {
  editing.value = false
  change.value = ''
  expired.value = !!action && Date.now() >= action.expiresAt
  if (action && !expired.value) {
    const timer = window.setTimeout(() => { expired.value = true }, action.expiresAt - Date.now())
    cleanup(() => window.clearTimeout(timer))
  }
}, { immediate: true })

async function edit() {
  editing.value = true
  await nextTick()
  editor.value?.focus()
}

function revise() {
  if (!props.active || !ready.value || !change.value.trim() || Date.now() >= (props.preview.action?.expiresAt ?? 0)) return
  const message = approval.value
    ? '请将刚才审批草稿的审批意见修改为' + JSON.stringify(change.value.trim())
    : '请按以下要求修改刚才的业务草稿：' + JSON.stringify(change.value.trim())
  emit('workflow', { kind: 'prepare', message: message + '。请重新生成摘要，等我确认。' })
}
const summary = ref<HTMLElement>()
const visible = ref(!document.hidden)
const failed = ref(false)
const updateVisibility = () => { visible.value = !document.hidden }
onMounted(() => document.addEventListener('visibilitychange', updateVisibility))
onBeforeUnmount(() => document.removeEventListener('visibilitychange', updateVisibility))

watchPostEffect((onCleanup) => {
  const preview = props.preview
  ready.value = false
  if (!visible.value || !summary.value?.isConnected || summary.value.textContent !== preview.text) return
  let active = true
  onCleanup(() => { active = false })
  failed.value = false
  preview.acknowledge().then(() => { if (active) ready.value = true })
    .catch(() => { if (active) failed.value = true })
})
</script>

<style scoped>
.draft-summary {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  line-height: 1.65;
}
</style>
<style scoped src="./workflowActions.css"></style>
