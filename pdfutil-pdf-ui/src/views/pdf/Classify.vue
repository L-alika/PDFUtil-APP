<template>
  <div class="p-6 space-y-4">
    <h2 class="text-lg font-bold">智能分类</h2>
    <p class="text-sm text-ink-secondary">规则引擎（不接外部 AI）：按文件名/扩展名/正文关键词/元数据/页数命中后归入文件夹、套元数据模板、打标签。命中多条时优先级最高（数字最小）的决定文件夹与模板，标签合并。先试运行预览，确认再执行，执行可整批回滚。</p>

    <div class="flex flex-wrap gap-2 text-sm">
      <button class="px-4 py-2 rounded-xl bg-brand-50 text-brand-600 border border-brand-100" @click="newRule">新建规则</button>
      <button class="px-4 py-2 rounded-xl border" :disabled="busy" @click="run(true)">试运行（全库预览）</button>
      <button class="px-4 py-2 rounded-xl border" :disabled="busy" @click="run(false)">执行分类（全库）</button>
      <button class="px-4 py-2 rounded-xl border" @click="loadAll">刷新</button>
    </div>
    <p v-if="message" class="text-sm">{{ message }}</p>

    <div class="border rounded-xl overflow-auto">
      <table class="w-full text-sm">
        <thead><tr class="text-left border-b"><th class="px-3 py-2">规则</th><th>优先级</th><th>条件</th><th>动作</th><th>启用/自动</th><th></th></tr></thead>
        <tbody>
          <tr v-for="r in rules" :key="r.id" class="border-b">
            <td class="px-3 py-2 font-medium">{{ r.name }}</td>
            <td>{{ r.priority }}</td>
            <td>{{ r.conditions.map(condText).join(r.matchMode === 'ANY' ? ' 或 ' : ' 且 ') }}</td>
            <td>{{ actionText(r.action) }}</td>
            <td>{{ r.enabled ? '启用' : '停用' }}{{ r.autoClassify ? ' · 自动' : '' }}</td>
            <td class="whitespace-nowrap">
              <button class="border rounded-lg px-2 py-1 mr-1" @click="editRule(r)">编辑</button>
              <button class="border rounded-lg px-2 py-1" @click="removeRule(r)">删除</button>
            </td>
          </tr>
          <tr v-if="!rules.length"><td colspan="6" class="px-3 py-3 text-ink-secondary">还没有规则，先新建一条。</td></tr>
        </tbody>
      </table>
    </div>

    <div v-if="form" class="border rounded-xl p-4 space-y-3 text-sm">
      <div class="font-semibold">{{ form.id ? '编辑规则' : '新建规则' }}</div>
      <div class="flex flex-wrap gap-3 items-center">
        <input v-model="form.name" class="border rounded-xl px-3 py-2 w-52" placeholder="规则名称" />
        <label>优先级 <input v-model.number="form.priority" type="number" class="border rounded-xl px-2 py-2 w-20" /></label>
        <select v-model="form.matchMode" class="border rounded-xl px-3 py-2"><option value="ALL">全部条件满足</option><option value="ANY">任一条件满足</option></select>
        <label><input type="checkbox" v-model="form.enabled" /> 启用</label>
        <label><input type="checkbox" v-model="form.autoClassify" /> 新文档自动套用</label>
      </div>
      <div v-for="(c, i) in form.conditions" :key="i" class="flex flex-wrap gap-2 items-center">
        <select v-model="c.type" class="border rounded-xl px-2 py-2">
          <option value="FILENAME_CONTAINS">文件名包含</option>
          <option value="FILENAME_REGEX">文件名正则</option>
          <option value="EXTENSION">扩展名（逗号分隔）</option>
          <option value="CONTENT_KEYWORD">正文/OCR 关键词</option>
          <option value="METADATA_CONTAINS">元数据包含</option>
          <option value="METADATA_EQUALS">元数据等于</option>
          <option value="PAGE_COUNT_RANGE">页数范围</option>
        </select>
        <input v-if="c.type.startsWith('METADATA')" v-model="c.fieldKey" class="border rounded-xl px-2 py-2 w-32" placeholder="字段key 如 retention" />
        <input v-if="c.type !== 'PAGE_COUNT_RANGE'" v-model="c.value" class="border rounded-xl px-2 py-2 flex-1 min-w-40" placeholder="条件值" />
        <template v-else>
          <input v-model.number="c.minPages" type="number" class="border rounded-xl px-2 py-2 w-24" placeholder="最小页" />
          <input v-model.number="c.maxPages" type="number" class="border rounded-xl px-2 py-2 w-24" placeholder="最大页" />
        </template>
        <button class="border rounded-lg px-2 py-1" @click="form.conditions.splice(i, 1)">删条件</button>
      </div>
      <button class="border rounded-lg px-3 py-1" @click="form.conditions.push({ type: 'FILENAME_CONTAINS', value: '' })">加条件</button>
      <div class="flex flex-wrap gap-3 items-center">
        <select v-model="form.action.folderId" class="border rounded-xl px-2 py-2">
          <option value="">不移动文件夹</option><option value="0">根目录</option>
          <option v-for="f in folders" :key="f.id" :value="f.id">{{ f.name }}</option>
        </select>
        <input v-model="form.action.targetFolderName" class="border rounded-xl px-2 py-2 w-44" placeholder="或新建文件夹名" />
        <select v-model="form.action.templateId" class="border rounded-xl px-2 py-2">
          <option value="">不套模板</option>
          <option v-for="t in templates" :key="t.id" :value="t.id">{{ t.name }}</option>
        </select>
        <input v-model="form.action.tags" class="border rounded-xl px-2 py-2 w-40" placeholder="标签（逗号分隔）" />
        <input v-model="form.action.category" class="border rounded-xl px-2 py-2 w-32" placeholder="门类" />
        <select v-model="form.action.retention" class="border rounded-xl px-2 py-2">
          <option value="">保管期限不建议</option><option>永久</option><option>定期30年</option><option>定期10年</option>
        </select>
        <select v-model="form.action.securityLevel" class="border rounded-xl px-2 py-2">
          <option value="">密级不建议</option><option>公开</option><option>内部</option><option>秘密</option><option>机密</option>
        </select>
        <label><input type="checkbox" v-model="form.action.overwriteMetadata" /> 覆盖已有元数据</label>
      </div>
      <div v-if="selectedTemplate" class="space-y-2">
        <div class="text-ink-secondary">模板字段填值（留空则用模板默认值；无默认值且留空的字段不写）</div>
        <div class="grid grid-cols-3 gap-2">
          <label v-for="f in selectedTemplate.fields" :key="f.key" class="text-xs text-ink-secondary">
            {{ f.label }}{{ f.required ? ' *' : '' }}
            <select v-if="f.type === 'ENUM'" v-model="form.action.metadataValues[f.key]" class="mt-0.5 w-full border rounded-lg px-2 py-1.5 text-sm">
              <option value="">（{{ f.defaultValue ? '默认 ' + f.defaultValue : '不填' }}）</option>
              <option v-for="o in f.options" :key="o" :value="o">{{ o }}</option>
            </select>
            <input v-else v-model="form.action.metadataValues[f.key]" :type="f.type === 'DATE' ? 'date' : 'text'"
              :placeholder="f.defaultValue ? '默认 ' + f.defaultValue : ''"
              class="mt-0.5 w-full border rounded-lg px-2 py-1.5 text-sm" />
          </label>
        </div>
      </div>
      <div class="flex gap-2">
        <button class="px-4 py-2 rounded-xl bg-brand-50 text-brand-600 border border-brand-100" :disabled="busy" @click="saveRule">保存规则</button>
        <button class="px-4 py-2 rounded-xl border" @click="form = null">取消</button>
      </div>
    </div>

    <div v-if="lastRun" class="border rounded-xl p-4 text-sm space-y-2">
      <div class="font-semibold">{{ lastRun.dryRun ? '试运行结果（未执行）' : '执行结果' }}：扫描 {{ lastRun.scanned }}，命中 {{ lastRun.matched }}<span v-if="!lastRun.dryRun">，已应用 {{ lastRun.applied }}，失败 {{ lastRun.failed }}</span></div>
      <div class="max-h-80 overflow-auto">
        <div v-for="it in lastRun.items" :key="it.docId" class="py-1 border-b">
          <span class="font-medium">{{ it.fileName }}</span>
          <span class="text-ink-secondary"> 命中 {{ it.matchedRuleNames.join('、') }} → {{ it.appliedActions.join('；') }}</span>
          <span v-if="it.error" class="text-red-600"> {{ it.error }}</span>
        </div>
        <div v-if="!lastRun.items.length" class="text-ink-secondary">没有文档命中。</div>
      </div>
    </div>

    <div class="border rounded-xl p-4 text-sm space-y-2">
      <div class="font-semibold">执行记录（可回滚）</div>
      <div v-for="r in runs" :key="r.id" class="flex flex-wrap gap-2 items-center border-b py-1">
        <span>{{ fmtTime(r.startedAt) }}</span><span>{{ r.trigger === 'AUTO' ? '自动' : '手动' }}</span>
        <span>命中 {{ r.matched }} 应用 {{ r.applied }} 失败 {{ r.failed }}</span><span>{{ r.status }}</span>
        <button v-if="r.status === 'COMPLETED' || r.status === 'PARTIAL'" class="border rounded-lg px-2 py-1" :disabled="busy" @click="rollback(r)">回滚</button>
      </div>
      <div v-if="!runs.length" class="text-ink-secondary">暂无执行记录。</div>
    </div>
  </div>
</template>

<script setup>
import { ref, computed, onMounted } from 'vue'
import request from '@/utils/request'

const rules = ref([]); const folders = ref([]); const templates = ref([]); const runs = ref([])
const form = ref(null); const lastRun = ref(null); const message = ref(''); const busy = ref(false)
const selectedTemplate = computed(() =>
  form.value ? templates.value.find(t => t.id === form.value.action.templateId) || null : null)

function emptyRule() {
  return { name: '', priority: 100, matchMode: 'ALL', enabled: true, autoClassify: false,
    conditions: [{ type: 'FILENAME_CONTAINS', value: '' }],
    action: { folderId: '', targetFolderName: '', templateId: '', tags: '', category: '', retention: '', securityLevel: '', metadataValues: {}, overwriteMetadata: false } }
}
function condText(c) {
  const names = { FILENAME_CONTAINS: '文件名含', FILENAME_REGEX: '文件名正则', EXTENSION: '扩展名', CONTENT_KEYWORD: '正文含', METADATA_EQUALS: '元数据=', METADATA_CONTAINS: '元数据含', PAGE_COUNT_RANGE: '页数' }
  if (c.type === 'PAGE_COUNT_RANGE') return `页数 ${c.minPages ?? ''}-${c.maxPages ?? ''}`
  return `${names[c.type] || c.type} ${c.fieldKey ? c.fieldKey + ':' : ''}${c.value || ''}`
}
function actionText(a) {
  const parts = []
  if (a.folderId) parts.push('归入文件夹')
  if (a.targetFolderName) parts.push('归入 ' + a.targetFolderName)
  if (a.templateId) parts.push('套模板')
  const mv = a.metadataValues ? Object.keys(a.metadataValues).length : 0
  if (mv) parts.push('填元数据 ' + mv + ' 字段')
  if (a.tags) parts.push('标签 ' + a.tags)
  if (a.category) parts.push('门类 ' + a.category)
  if (a.retention) parts.push(a.retention)
  if (a.securityLevel) parts.push(a.securityLevel)
  return parts.join('；') || '-'
}
function fmtTime(ts) { return ts ? new Date(ts).toLocaleString() : '' }

async function loadAll() {
  try {
    const [r, f, t, runsRes] = await Promise.all([
      request.get('/pdf/classify/rules'), request.get('/server/doc/folders'),
      request.get('/pdf/metadata/templates'), request.get('/pdf/classify/runs?limit=20')])
    rules.value = r.data || []; folders.value = f.data || []; templates.value = t.data || []; runs.value = runsRes.data || []
  } catch (e) { message.value = e.message }
}
function newRule() { form.value = emptyRule() }
function editRule(r) {
  form.value = JSON.parse(JSON.stringify(r))
  form.value.action = { ...emptyRule().action, ...form.value.action }
  if (!form.value.action.metadataValues) form.value.action.metadataValues = {}
}
async function saveRule() {
  busy.value = true
  try {
    // 只存所选模板字段的非空填值：空值留给模板默认值，换模板后的过期字段不带进规则
    if (selectedTemplate.value) {
      const values = {}
      for (const f of selectedTemplate.value.fields) {
        const v = form.value.action.metadataValues[f.key]
        if (v != null && String(v).trim() !== '') values[f.key] = v
      }
      form.value.action.metadataValues = values
    }
    await request.post('/pdf/classify/rules', form.value)
    message.value = '规则已保存'; form.value = null; await loadAll()
  } catch (e) { message.value = e.message } finally { busy.value = false }
}
async function removeRule(r) {
  if (!confirm(`删除规则「${r.name}」？`)) return
  try { await request.delete(`/pdf/classify/rules/${r.id}`); await loadAll() } catch (e) { message.value = e.message }
}
async function run(dry) {
  if (!dry && !confirm('对全库执行分类？执行记录可回滚。')) return
  busy.value = true
  try {
    const res = await request.post(dry ? '/pdf/classify/dry-run' : '/pdf/classify/execute', {})
    lastRun.value = res.data; await loadAll()
  } catch (e) { message.value = e.message } finally { busy.value = false }
}
async function rollback(r) {
  if (!confirm('回滚这次分类（恢复原文件夹/标签/元数据）？')) return
  busy.value = true
  try { await request.post(`/pdf/classify/runs/${r.id}/rollback`); message.value = '已回滚'; await loadAll() }
  catch (e) { message.value = e.message } finally { busy.value = false }
}
onMounted(loadAll)
</script>
