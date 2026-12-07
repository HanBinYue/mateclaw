type Decision = 'agree' | 'refuse'
const ruoyiKinds = { leave: '请假', overtime: '加班登记', trip: '出差', reimbursement: '报销' } as const
const object = (v: unknown): v is Record<string, unknown> => v !== null && typeof v === 'object'
const yunzhiId = (v: unknown): v is string => typeof v === 'string' && /^[a-zA-Z0-9_:-]{1,128}$/.test(v)

export interface ApprovalTaskChoice {
  key: string
  label: string
  targetText: string
  decisions: Decision[]
  commentRequired: boolean
  commentMaxLength: number
}

// approvalTaskSource is assigned by the backend after validating the signed MCP audience.
// Only stable identifiers enter the preparation prompt. Display labels never become instructions.
export function approvalTaskChoices(source: unknown, data: unknown): ApprovalTaskChoice[] {
  if ((source !== 'ruoyi' && source !== 'yunzhi') || !object(data) || !Array.isArray(data.items)
      || data.items.length > 30) return []
  const choices: ApprovalTaskChoice[] = []
  const seen = new Set<string>()
  for (const item of data.items) {
    if (!object(item) || !object(item.target) || item.target.system !== source
        || typeof item.label !== 'string' || !item.label.trim() || item.label.length > 240
        || !Array.isArray(item.decisions) || !item.decisions.length
        || !item.decisions.every(v => v === 'agree' || v === 'refuse')
        || typeof item.commentRequired !== 'boolean' || typeof item.commentMaxLength !== 'number'
        || !Number.isSafeInteger(item.commentMaxLength) || item.commentMaxLength < 1 || item.commentMaxLength > 1000) return []
    const target = item.target
    let targetText: string
    if (source === 'ruoyi') {
      if (typeof target.kind !== 'string' || !Object.hasOwn(ruoyiKinds, target.kind)
          || typeof target.id !== 'number' || !Number.isSafeInteger(target.id) || target.id <= 0) return []
      targetText = '若依' + ruoyiKinds[target.kind as keyof typeof ruoyiKinds] + '单（ID ' + target.id + '）'
    } else {
      if (!yunzhiId(target.taskId) || !yunzhiId(target.processInstanceId)) return []
      targetText = '云智待办（任务 ID ' + target.taskId + '，流程实例 ID ' + target.processInstanceId + '）'
    }
    if (seen.has(targetText)) return []
    seen.add(targetText)
    choices.push({ key: targetText, targetText, label: item.label, decisions: [...new Set<Decision>(item.decisions)],
      commentRequired: item.commentRequired, commentMaxLength: item.commentMaxLength })
  }
  return choices
}
