<script setup lang="ts">
import { computed, ref, onMounted, onBeforeUnmount, watch } from 'vue'
import { useThemeStore } from '@/stores/useThemeStore'
import { safeChartOption } from './safety'
const props = defineProps<{ data: Record<string, unknown> }>()
const theme = useThemeStore()
const host = ref<HTMLElement | null>(null)
const error = ref(false)
const option = computed(() => safeChartOption(props.data))
let chart: import('echarts').ECharts | undefined
let chartIsDark: boolean | undefined
let observer: ResizeObserver | undefined
let generation = 0
async function render() {
  const current = ++generation
  try {
    const echarts = await import('echarts')
    if (current !== generation || !host.value) return
    if (!chart || chartIsDark !== theme.isDark) {
      chart?.dispose()
      chart = undefined
      chart = echarts.init(host.value, theme.isDark ? 'dark' : undefined, { renderer: 'canvas' })
      chartIsDark = theme.isDark
    }
    chart.setOption(option.value, { notMerge: true })
    error.value = false
  } catch {
    if (current !== generation) return
    chart?.dispose()
    chart = undefined
    error.value = true
  }
}
onMounted(() => {
  observer = new ResizeObserver(() => chart?.resize())
  if (host.value) observer.observe(host.value)
  void render()
})
// History polling returns fresh objects even when the displayed chart is identical.
watch([() => JSON.stringify(option.value), () => theme.isDark], render)
onBeforeUnmount(() => { generation++; observer?.disconnect(); chart?.dispose() })
</script>
<template>
  <div class="tool-result-chart" ref="host" role="img" aria-label="Tool result chart" />
  <pre v-if="error">{{ JSON.stringify(data, null, 2) }}</pre>
</template>
<style scoped>.tool-result-chart { width: 100%; height: 350px; }</style>
