<template>
  <div class="p-6 space-y-4">
    <h2 class="text-lg font-bold">转换统计</h2>
    <p class="text-sm text-ink-secondary">聚合任务中心与转换记录（已去重）：转换量、成功率、平均耗时、模式/类型分布、OCR 页数、失败原因。</p>
    <div class="flex flex-wrap gap-2 text-sm items-center">
      <select v-model="granularity" class="border rounded-xl px-3 py-2" @change="load">
        <option value="day">按日（近30天）</option><option value="week">按周（近12周）</option><option value="month">按月（近12月）</option>
      </select>
      <button class="px-4 py-2 rounded-xl border" @click="load">刷新</button>
      <button class="px-4 py-2 rounded-xl border" @click="exportCsv">导出 CSV</button>
    </div>
    <p v-if="message" class="text-sm">{{ message }}</p>
    <template v-if="data">
      <div class="grid grid-cols-2 md:grid-cols-4 gap-3 text-sm">
        <div class="border rounded-xl p-3"><div class="text-ink-secondary">转换总量</div><div class="text-xl font-bold">{{ data.totals.total }}</div></div>
        <div class="border rounded-xl p-3"><div class="text-ink-secondary">成功率</div><div class="text-xl font-bold">{{ data.totals.successRate == null ? '-' : data.totals.successRate + '%' }}</div><div>成功 {{ data.totals.success }} / 失败 {{ data.totals.failed }}</div></div>
        <div class="border rounded-xl p-3"><div class="text-ink-secondary">平均耗时</div><div class="text-xl font-bold">{{ fmtDur(data.totals.avgDurationMs) }}</div></div>
        <div class="border rounded-xl p-3"><div class="text-ink-secondary">文档 / OCR 页数</div><div class="text-xl font-bold">{{ data.documents.documents }} / {{ data.documents.ocrPages }}</div><div>总页数 {{ data.documents.totalPages }}</div></div>
      </div>

      <div class="border rounded-xl p-4">
        <div class="font-semibold text-sm mb-2">趋势（柱=总量，绿=成功）</div>
        <svg :viewBox="`0 0 ${Math.max(data.trend.length * 28, 280)} 160`" class="w-full" role="img" aria-label="转换趋势图">
          <g v-for="(b, i) in data.trend" :key="b.bucket">
            <rect :x="i * 28 + 4" :y="130 - barH(b.total)" width="18" :height="barH(b.total)" fill="#cbd5e1" rx="2"><title>{{ b.bucket }} 总量 {{ b.total }}</title></rect>
            <rect :x="i * 28 + 4" :y="130 - barH(b.success)" width="18" :height="barH(b.success)" fill="#22c55e" rx="2"><title>{{ b.bucket }} 成功 {{ b.success }}</title></rect>
            <text v-if="i % labelStep === 0" :x="i * 28 + 13" y="146" font-size="8" text-anchor="middle" fill="#64748b">{{ shortBucket(b.bucket) }}</text>
          </g>
        </svg>
        <div class="overflow-auto max-h-56">
          <table class="w-full text-sm">
            <thead><tr class="text-left border-b"><th class="py-1">周期</th><th>总量</th><th>成功</th><th>失败</th><th>成功率</th><th>平均耗时</th></tr></thead>
            <tbody><tr v-for="b in data.trend" :key="b.bucket" class="border-b">
              <td class="py-1">{{ b.bucket }}</td><td>{{ b.total }}</td><td>{{ b.success }}</td><td>{{ b.failed }}</td>
              <td>{{ b.successRate == null ? '-' : b.successRate + '%' }}</td><td>{{ fmtDur(b.avgDurationMs) }}</td>
            </tr></tbody>
          </table>
        </div>
      </div>

      <div class="grid md:grid-cols-3 gap-3 text-sm">
        <div class="border rounded-xl p-4"><div class="font-semibold mb-2">按模式</div>
          <div v-for="d in data.byMode" :key="d.name" class="flex justify-between border-b py-1"><span>{{ d.name }}</span><span>{{ d.total }}（成功 {{ d.success }}）</span></div>
          <div v-if="!data.byMode.length" class="text-ink-secondary">暂无数据</div></div>
        <div class="border rounded-xl p-4"><div class="font-semibold mb-2">按文件类型</div>
          <div v-for="d in data.byExt" :key="d.name" class="flex justify-between border-b py-1"><span>.{{ d.name }}</span><span>{{ d.total }}（成功 {{ d.success }}）</span></div>
          <div v-if="!data.byExt.length" class="text-ink-secondary">暂无数据</div></div>
        <div class="border rounded-xl p-4"><div class="font-semibold mb-2">失败原因 Top</div>
          <div v-for="d in data.failureTop" :key="d.reason" class="flex justify-between gap-2 border-b py-1"><span class="break-all">{{ d.reason }}</span><span>{{ d.count }}</span></div>
          <div v-if="!data.failureTop.length" class="text-ink-secondary">暂无失败</div></div>
      </div>
    </template>
  </div>
</template>

<script setup>
import { ref, computed, onMounted } from 'vue'
import request from '@/utils/request'

const granularity = ref('day')
const data = ref(null)
const message = ref('')
const labelStep = computed(() => granularity.value === 'day' ? 5 : 1)
const maxTotal = computed(() => Math.max(1, ...(data.value?.trend || []).map(b => b.total)))
function barH(v) { return Math.round(v / maxTotal.value * 120) }
function shortBucket(b) { return granularity.value === 'day' ? b.slice(5) : b }
function fmtDur(ms) {
  if (ms == null) return '-'
  return ms < 1000 ? ms + 'ms' : (ms / 1000).toFixed(1) + 's'
}
async function load() {
  try {
    const res = await request.get(`/pdf/stats/overview?granularity=${granularity.value}`)
    data.value = res.data
  } catch (e) { message.value = e.message }
}
async function exportCsv() {
  try {
    const res = await request.get(`/pdf/stats/export.csv?granularity=${granularity.value}`, { responseType: 'blob' })
    const url = URL.createObjectURL(res.data)
    const a = document.createElement('a')
    a.href = url; a.download = 'convert-stats.csv'; a.click()
    URL.revokeObjectURL(url)
  } catch (e) { message.value = e.message }
}
onMounted(load)
</script>
