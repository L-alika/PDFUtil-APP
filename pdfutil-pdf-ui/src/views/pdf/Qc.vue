<template>
  <div class="p-6 space-y-4">
    <h2 class="text-lg font-bold">转换前质检</h2>
    <p class="text-sm text-ink-secondary">对图片/PDF 做完整性、分辨率、空白页、模糊等检测，转换前找出需重扫的文件。</p>
    <div class="flex gap-2">
      <input v-model="path" class="flex-1 border rounded-xl px-3 py-2 text-sm" placeholder="输入目录或文件路径，如 D:\scans\2026" @keyup.enter="start" />
      <label class="flex items-center gap-1 text-sm"><input type="checkbox" v-model="recursive" />含子目录</label>
      <button class="px-4 py-2 rounded-xl bg-brand-600 text-white text-sm disabled:opacity-50" :disabled="running || !path" @click="start">
        {{ running ? '质检中…' : '开始质检' }}
      </button>
      <button v-if="job" class="px-4 py-2 rounded-xl border text-sm" @click="exportCsv">导出 CSV</button>
    </div>
    <div v-if="error" class="text-sm text-red-600">{{ error }}</div>
    <template v-if="job">
      <div class="grid grid-cols-4 gap-3">
        <div class="border rounded-xl p-3"><div class="text-xs text-ink-muted">总数</div><div class="text-xl font-bold">{{ job.summary.total }}</div></div>
        <div class="border rounded-xl p-3"><div class="text-xs text-ink-muted">通过</div><div class="text-xl font-bold text-green-600">{{ job.summary.pass }}</div></div>
        <div class="border rounded-xl p-3"><div class="text-xs text-ink-muted">警告</div><div class="text-xl font-bold text-amber-600">{{ job.summary.warn }}</div></div>
        <div class="border rounded-xl p-3"><div class="text-xs text-ink-muted">不合格</div><div class="text-xl font-bold text-red-600">{{ job.summary.fail }}</div></div>
      </div>
      <div v-if="job.status === 'RUNNING'" class="text-sm">已检 {{ job.results.length }} / {{ job.summary.total }}…</div>
      <div class="flex gap-2 text-sm">
        <button v-for="f in filters" :key="f.value" class="px-3 py-1 rounded-full border" :class="filter === f.value ? 'bg-brand-50 text-brand-600 border-brand-100' : ''" @click="filter = f.value">{{ f.label }}</button>
      </div>
      <table class="w-full text-sm border-collapse">
        <thead><tr class="text-left border-b"><th class="py-2">文件</th><th>结论</th><th>问题项</th></tr></thead>
        <tbody>
          <tr v-for="r in filtered" :key="r.path" class="border-b align-top">
            <td class="py-2 pr-2"><div>{{ r.fileName }}</div><div class="text-xs text-ink-muted break-all">{{ r.path }}</div></td>
            <td><span :class="badge(r.status)">{{ statusCn(r.status) }}</span></td>
            <td>
              <div v-for="(c, i) in issues(r)" :key="i" class="text-xs">
                <span :class="badge(c.status)">{{ statusCn(c.status) }}</span>
                {{ c.name }}：{{ c.measured }}<span v-if="c.message">（{{ c.message }}）</span>
              </div>
              <div v-if="!issues(r).length" class="text-xs text-ink-muted">全部通过</div>
            </td>
          </tr>
        </tbody>
      </table>
    </template>
  </div>
</template>

<script setup>
import { computed, onBeforeUnmount, ref } from 'vue'
import request from '@/utils/request'

const path = ref('')
const recursive = ref(true)
const running = ref(false)
const error = ref('')
const job = ref(null)
const filter = ref('ALL')
const filters = [
  { value: 'ALL', label: '全部' },
  { value: 'FAIL', label: '只看不合格' },
  { value: 'WARN', label: '只看警告' },
  { value: 'PASS', label: '只看通过' }
]
let timer = null

const filtered = computed(() => {
  if (!job.value) return []
  if (filter.value === 'ALL') return job.value.results
  return job.value.results.filter(r => r.status === filter.value)
})

const statusCn = s => (s === 'FAIL' ? '不合格' : s === 'WARN' ? '警告' : '通过')
const badge = s => (s === 'FAIL' ? 'text-red-600 font-medium' : s === 'WARN' ? 'text-amber-600 font-medium' : 'text-green-600 font-medium')
const issues = r => r.checks.filter(c => c.status !== 'PASS')

async function start() {
  error.value = ''
  running.value = true
  try {
    const res = await request.post('/pdf/qc/jobs', { path: path.value, recursive: recursive.value })
    job.value = res.data
    if (job.value.status === 'RUNNING') poll()
    else running.value = false
  } catch (e) {
    error.value = e.message || '质检提交失败'
    running.value = false
  }
}

function poll() {
  clearInterval(timer)
  timer = setInterval(async () => {
    try {
      const res = await request.get(`/pdf/qc/jobs/${job.value.id}`)
      job.value = res.data
      if (job.value.status !== 'RUNNING') {
        clearInterval(timer)
        running.value = false
      }
    } catch (e) {
      clearInterval(timer)
      running.value = false
      error.value = e.message || '查询质检进度失败'
    }
  }, 2000)
}

async function exportCsv() {
  const res = await request.get(`/pdf/qc/jobs/${job.value.id}/export`, { responseType: 'blob' })
  const url = URL.createObjectURL(res.data)
  const a = document.createElement('a')
  a.href = url
  a.download = `preflight-qc-${job.value.id}.csv`
  a.click()
  URL.revokeObjectURL(url)
}

onBeforeUnmount(() => clearInterval(timer))
</script>
