<template>
  <div class="p-6 space-y-4">
    <h2 class="text-lg font-bold">文件夹监控自动转换归档</h2>
    <p class="text-sm text-ink-secondary">
      监控源目录，新文件稳定后自动建批量任务转换。定时扫描（网络盘同样可靠），
      已处理文件按大小/时间/哈希去重，重启不重复；失败自动退避重试。
    </p>

    <div class="border rounded-2xl p-4 space-y-3">
      <div class="font-semibold text-sm">{{ form.id ? '编辑规则' : '新建规则' }}</div>
      <div class="flex flex-wrap gap-2">
        <input v-model="form.name" class="border rounded-xl px-3 py-2 text-sm w-48" placeholder="规则名称" />
        <input v-model="form.sourceDir" class="flex-1 min-w-64 border rounded-xl px-3 py-2 text-sm" placeholder="源目录（绝对路径）" />
        <input v-model="form.outputDir" class="flex-1 min-w-64 border rounded-xl px-3 py-2 text-sm" placeholder="输出目录（空=默认输出目录）" />
      </div>
      <div class="flex flex-wrap gap-3 items-center text-sm">
        <label>模式
          <select v-model="form.outputMode" class="border rounded-lg px-2 py-1">
            <option value="double">双层 PDF</option><option value="single">单层 PDF</option>
            <option value="split">拆分</option><option value="double_ofd">双层 OFD</option>
            <option value="single_ofd">单层 OFD</option>
          </select>
        </label>
        <label>归档规则
          <select v-model.number="form.folderCreateRule" class="border rounded-lg px-2 py-1">
            <option :value="0">不建子目录</option><option :value="1">按档号</option>
            <option :value="2">按档号(件)</option><option :value="3">保留目录结构</option>
            <option :value="4">保留结构+路径命名</option><option :value="5">原文件名</option>
            <option :value="6">规则6</option><option :value="7">规则7</option>
          </select>
        </label>
        <input v-model="form.extensionsText" class="border rounded-lg px-2 py-1 w-56" placeholder="文件类型如 pdf,jpg,tif（空=全部支持）" />
        <label><input type="checkbox" v-model="form.includeSubdirs" />含子目录</label>
        <label>扫描间隔(秒) <input v-model.number="form.scanIntervalSec" type="number" min="5" max="3600" class="w-20 border rounded-lg px-2 py-1" /></label>
        <label>稳定次数 <input v-model.number="form.stableScans" type="number" min="1" max="10" class="w-16 border rounded-lg px-2 py-1" /></label>
        <label>最大重试 <input v-model.number="form.maxRetries" type="number" min="0" max="10" class="w-16 border rounded-lg px-2 py-1" /></label>
      </div>
      <div class="flex flex-wrap gap-3 items-center text-sm">
        <label>源文件处置
          <select v-model="form.disposition" class="border rounded-lg px-2 py-1">
            <option value="KEEP">保留</option>
            <option value="MOVE">移到已处理目录</option>
            <option value="DELETE">删除（不可恢复）</option>
          </select>
        </label>
        <input v-if="form.disposition === 'MOVE'" v-model="form.processedDir"
          class="flex-1 min-w-64 border rounded-xl px-3 py-2" placeholder="已处理目录（空=源目录下 _processed）" />
        <label v-if="form.disposition === 'DELETE'" class="text-red-600">
          <input type="checkbox" v-model="form.confirmDelete" />我确认转换成功后删除源文件，不可恢复
        </label>
        <label><input type="checkbox" v-model="form.enabled" />启用</label>
        <button class="px-4 py-2 rounded-xl bg-brand-600 text-white disabled:opacity-50"
          :disabled="saving" @click="save">{{ form.id ? '保存修改' : '创建规则' }}</button>
        <button v-if="form.id" class="px-4 py-2 rounded-xl border" @click="resetForm">取消编辑</button>
      </div>
      <div v-if="error" class="text-sm text-red-600">{{ error }}</div>
    </div>

    <div v-for="rule in rules" :key="rule.id" class="border rounded-2xl p-4 space-y-2">
      <div class="flex flex-wrap items-center gap-2">
        <span class="font-semibold">{{ rule.name }}</span>
        <span class="text-xs px-2 py-0.5 rounded-full" :class="rule.enabled ? 'bg-green-50 text-green-600' : 'bg-gray-100 text-gray-500'">
          {{ rule.enabled ? '监控中' : '已停用' }}
        </span>
        <span v-if="rule.scanning" class="text-xs text-brand-600">扫描中…</span>
        <span v-if="rule.submittedCount" class="text-xs text-amber-600">处理中 {{ rule.submittedCount }} 个</span>
        <span class="text-xs text-ink-secondary">完成 {{ rule.doneCount }} · 失败 {{ rule.failedCount }}</span>
        <span class="flex-1"></span>
        <button class="px-3 py-1.5 rounded-lg border text-sm" @click="scan(rule)">立即扫描</button>
        <button class="px-3 py-1.5 rounded-lg border text-sm" @click="toggle(rule)">{{ rule.enabled ? '停用' : '启用' }}</button>
        <button v-if="rule.failedCount" class="px-3 py-1.5 rounded-lg border text-sm" @click="retry(rule)">重试失败</button>
        <button class="px-3 py-1.5 rounded-lg border text-sm" @click="edit(rule)">编辑</button>
        <button class="px-3 py-1.5 rounded-lg border text-sm text-red-600" @click="remove(rule)">删除</button>
      </div>
      <div class="text-xs text-ink-secondary break-all">
        {{ rule.sourceDir }} → {{ rule.outputDir || '默认输出目录' }} · 每 {{ rule.scanIntervalSec }} 秒扫描
        <span v-if="rule.lastScanAt">· 上次 {{ fmtTime(rule.lastScanAt) }}</span>
      </div>
      <div v-if="rule.lastError" class="text-xs text-red-600">{{ rule.lastError }}</div>
      <div v-for="(w, i) in rule.warnings" :key="i" class="text-xs text-amber-600">{{ w }}</div>
    </div>
    <div v-if="!rules.length" class="text-sm text-ink-secondary">还没有监控规则，在上方创建。</div>

    <div class="grid md:grid-cols-2 gap-4">
      <div class="border rounded-2xl p-4">
        <div class="font-semibold text-sm mb-2">最近处理记录</div>
        <div v-for="(h, i) in history" :key="i" class="py-1.5 border-b text-xs">
          <span :class="statusClass(h.status)">{{ h.status }}</span>
          <span class="text-ink-secondary"> {{ fmtTime(h.at) }} {{ h.ruleName }}</span>
          <div class="break-all">{{ h.path || '' }} {{ h.message }}</div>
        </div>
        <div v-if="!history.length" class="text-xs text-ink-secondary">暂无记录</div>
      </div>
      <div class="border rounded-2xl p-4">
        <div class="font-semibold text-sm mb-2">失败清单</div>
        <div v-for="(f, i) in failed" :key="i" class="py-1.5 border-b text-xs">
          <span class="text-red-600">{{ f.status }}</span>
          <span class="text-ink-secondary"> 已尝试 {{ f.attempts }} 次</span>
          <div class="break-all">{{ f.path }}</div>
          <div class="text-red-600 break-all">{{ f.error }}</div>
        </div>
        <div v-if="!failed.length" class="text-xs text-ink-secondary">暂无失败</div>
      </div>
    </div>
  </div>
</template>

<script setup>
import { onMounted, onUnmounted, ref } from 'vue'
import request from '@/utils/request'

const rules = ref([]); const history = ref([]); const failed = ref([])
const error = ref(''); const saving = ref(false)
let timer = null
let loadSeq = 0

const blank = () => ({
  id: null, name: '', sourceDir: '', outputDir: '', outputMode: 'double',
  filenamePrefix: '', filenameSuffix: '', sortRule: 3, folderCreateRule: 4, pdfNameSource: 1,
  extensionsText: '', includeSubdirs: true, enabled: true,
  scanIntervalSec: 30, stableScans: 2, maxRetries: 3,
  disposition: 'KEEP', processedDir: '', confirmDelete: false
})
const form = ref(blank())
const resetForm = () => { form.value = blank(); error.value = '' }
const fmtTime = ts => ts ? new Date(ts).toLocaleString() : ''
const statusClass = s => s === 'DONE' ? 'text-green-600'
  : (s && s.startsWith('FAILED')) || s === 'DONE_DISPOSITION_FAILED' ? 'text-red-600' : 'text-amber-600'

async function load() {
  const seq = ++loadSeq
  try {
    const [r, h, f] = await Promise.all([
      request.get('/pdf/watch/rules'),
      request.get('/pdf/watch/history', { params: { limit: 50 } }),
      request.get('/pdf/watch/failed')
    ])
    if (seq !== loadSeq) return
    rules.value = r.data || []
    history.value = h.data || []
    failed.value = f.data || []
  } catch (e) { /* 轮询失败静默，下次重试 */ }
}

async function save() {
  error.value = ''
  if (form.value.disposition === 'DELETE' && !form.value.confirmDelete) {
    error.value = '删除源文件不可恢复，请先勾选确认'
    return
  }
  saving.value = true
  const body = { ...form.value }
  body.extensions = form.value.extensionsText.split(/[,，\s]+/).map(s => s.trim()).filter(Boolean)
  delete body.extensionsText; delete body.confirmDelete
  const confirm = form.value.confirmDelete
  try {
    if (form.value.id) {
      await request.put(`/pdf/watch/rules/${form.value.id}`, body, { params: { confirmDelete: confirm } })
    } else {
      await request.post('/pdf/watch/rules', body, { params: { confirmDelete: confirm } })
    }
    resetForm()
    await load()
  } catch (e) {
    error.value = e.message || '保存失败'
  } finally { saving.value = false }
}

function edit(rule) {
  form.value = { ...blank(), ...rule, extensionsText: (rule.extensions || []).join(','), confirmDelete: false }
  window.scrollTo({ top: 0, behavior: 'smooth' })
}
async function toggle(rule) {
  await request.post(`/pdf/watch/rules/${rule.id}/${rule.enabled ? 'disable' : 'enable'}`)
  await load()
}
async function scan(rule) {
  try { await request.post(`/pdf/watch/rules/${rule.id}/scan`) } catch (e) { error.value = e.message }
  setTimeout(load, 1500)
}
async function retry(rule) {
  await request.post(`/pdf/watch/rules/${rule.id}/retry-failed`)
  await load()
}
async function remove(rule) {
  if (!window.confirm(`删除监控规则「${rule.name}」？已处理记录一并清除，源文件不受影响。`)) return
  await request.delete(`/pdf/watch/rules/${rule.id}`)
  await load()
}

onMounted(() => { load(); timer = setInterval(load, 5000) })
onUnmounted(() => { if (timer) clearInterval(timer) })
</script>
