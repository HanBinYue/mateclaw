<script setup lang="ts">
import { nextTick, ref, useId } from 'vue'
import type { ApprovalTaskChoice } from './approvalTasks'
const props = defineProps<{ items: ApprovalTaskChoice[]; active?: boolean }>()
const emit = defineEmits<{ prepare: [message: string] }>()
const selected = ref('')
const decision = ref<'agree' | 'refuse'>('agree')
const opinion = ref('')
const editorId = useId()
async function choose(item: ApprovalTaskChoice, value: 'agree' | 'refuse') {
  if (selected.value !== item.key) opinion.value = ''
  selected.value = item.key
  decision.value = value
  await nextTick()
  document.getElementById(editorId)?.focus()
}
function prepare(item: ApprovalTaskChoice) {
  const text = opinion.value.trim()
  if (!props.active || selected.value !== item.key || !item.decisions.includes(decision.value)
      || (!text && item.commentRequired) || text.length > item.commentMaxLength) return
  emit('prepare', '为' + item.targetText + '准备' + (decision.value === 'agree' ? '同意' : '驳回') + '审批草稿，'
    + (text ? '审批意见为' + JSON.stringify(text) : '审批意见留空') + '。展示审批摘要，等我确认审批。')
}
</script>
<template>
  <ul class="approval-tasks">
    <li v-for="item in items" :key="item.key">
      <strong>{{ item.label }}</strong>
      <div v-if="active" class="workflow-actions">
        <button v-for="d in item.decisions" :key="d" type="button"
          :aria-pressed="selected === item.key && decision === d" @click="choose(item, d)">
          {{ $t('chat.workflow.' + d) }}
        </button>
      </div>
      <form v-if="active && selected === item.key" class="workflow-form" @submit.prevent="prepare(item)">
        <label :for="editorId">{{ $t(item.commentRequired ? 'chat.workflow.opinionRequired' : 'chat.workflow.opinionOptional') }}</label>
        <textarea :id="editorId" v-model="opinion" rows="2" :required="item.commentRequired" :maxlength="item.commentMaxLength" />
        <div class="workflow-actions">
          <button type="submit" class="workflow-primary" :disabled="item.commentRequired && !opinion.trim()">
            {{ $t(decision === 'agree' ? 'chat.workflow.previewAgree' : 'chat.workflow.previewRefuse') }}
          </button>
          <button type="button" @click="selected = ''; opinion = ''">{{ $t('common.cancel') }}</button>
        </div>
      </form>
    </li>
  </ul>
</template>
<style scoped src="../workflowActions.css"></style>
<style scoped>
.approval-tasks { list-style: none; padding: 0; margin: 0; }
.approval-tasks li { padding: 8px 0; }
.approval-tasks li + li { border-top: 1px solid var(--mc-border); }
button[aria-pressed="true"] { border-color: var(--mc-primary); }
</style>
