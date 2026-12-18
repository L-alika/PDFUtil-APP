<template>
  <div class="p-6 space-y-4">
    <h2 class="text-lg font-bold">档案元数据模板</h2>
    <p class="text-sm text-ink-secondary">维护著录模板，批量套用到文档，校验后导出档案目录供档案系统导入。</p>
    <div v-if="error" class="text-sm text-red-600">{{ error }}</div>
    <div v-if="notice" class="text-sm text-green-600">{{ notice }}</div>

    <div class="flex flex-wrap gap-2 items-center">
      <select v-model="templateId" class="border rounded-xl px-3 py-2 text-sm" @change="onTemplateChange">
        <option v-for="t in templates" :key="t.id" :value="t.id">{{ t.name }}{{ t.builtin ? '（内置）' : '' }}</option>
      </select>
      <button class="px-3 py-2 rounded-xl border text-sm" @click="copyTemplate">复制为新模板</button>
      <button class="px-3 py-2 rounded-xl border text-sm" @click="saveTemplate">保存模板</button>
      <button v-if="current && !current.builtin" class="px-3 py-2 rounded-xl border text-sm text-red-600" @click="deleteTemplate">删除模板</button>
      <span class="flex-1"></span>
      <button class="px-3 py-2 rounded-xl border text-sm" @click="exportCatalog('xlsx')">导出 Excel 目录</button>
      <button class="px-3 py-2 rounded-xl border text-sm" @click="exportCatalog('csv')">导出 CSV</button>
      <label class="px-3 py-2 rounded-xl border text-sm cursor-pointer">
        导入回填
        <input type="file" accept=".xlsx,.csv" class="hidden" @change="importCatalog" />
      </label>
    </div>

    <div v-if="current" class="border rounded-xl p-3 space-y-2">
      <div class="flex gap-2">
        <input v-model="current.name" class="border rounded-lg px-2 py-1 text-sm w-56" placeholder="模板名称" />
        <input v-model="current.description" class="border rounded-lg px-2 py-1 text-sm flex-1" placeholder="说明" />
        <button class="px-2 py-1 rounded-lg border text-sm" @click="addField">加字段</button>
      </div>
      <table class="w-full text-sm border-collapse">
        <thead><tr class="text-left border-b"><th class="py-1">字段名</th><th>key</th><th>类型</th><th>必填</th><th>默认值</th><th>枚举选项（逗号分隔）</th><th></th></tr></thead>
        <tbody>
          <tr v-for="(f, i) in current.fields" :key="i" class="border-b">
            <td class="py-1 pr-2"><input v-model="f.label" class="border rounded px-1 py-0.5 w-28" /></td>
            <td class="pr-2"><input v-model="f.key" class="border rounded px-1 py-0.5 w-32 font-mono text-xs" /></td>
            <td class="pr-2">
              <select v-model="f.type" class="border rounded px-1 py-0.5">
                <option value="TEXT">文本</option><option value="DATE">日期</option>
                <option value="ENUM">枚举</option><option value="NUMBER">数字</option>
              </select>
            </td>
            <td class="pr-2"><input type="checkbox" v-model="f.required" /></td>
            <td class="pr-2"><input v-model="f.defaultValue" class="border rounded px-1 py-0.5 w-28" /></td>
            <td class="pr-2"><input :value="(f.options || []).join(',')" class="border rounded px-1 py-0.5 w-52"
              @input="f.options = $event.target.value.split(',').map(s => s.trim()).filter(Boolean)" /></td>
            <td><button class="text-red-600 text-xs" @click="current.fields.splice(i, 1)">删</button></td>
          </tr>
        </tbody>
      </table>
    </div>

    <div v-if="current" class="border rounded-xl p-3 space-y-3">
      <div class="font-medium text-sm">批量套用</div>
      <div class="grid grid-cols-3 gap-2">
        <label v-for="f in current.fields" :key="f.key" class="text-xs text-ink-secondary">
          {{ f.label }}{{ f.required ? ' *' : '' }}
          <select v-if="f.type === 'ENUM'" v-model="common[f.key]" class="mt-0.5 w-full border rounded-lg px-2 py-1.5 text-sm">
            <option value="">（不填）</option>
            <option v-for="o in f.options" :key="o" :value="o">{{ o }}</option>
          </select>
          <input v-else v-model="common[f.key]" :type="f.type === 'DATE' ? 'date' : 'text'"
            class="mt-0.5 w-full border rounded-lg px-2 py-1.5 text-sm" />
        </label>
      </div>
      <div class="flex flex-wrap gap-2 items-center text-sm">
        <input v-model="extractPattern" class="border rounded-lg px-2 py-1.5 font-mono text-xs w-96"
          placeholder="档号提取模式，如 {quanzongHao}-{muluHao}-{anjuanHao}-{jianHao}" />
        <label class="flex items-center gap-1"><input type="checkbox" v-model="overwrite" />覆盖已有值</label>
        <button class="px-3 py-1.5 rounded-xl bg-brand-600 text-white disabled:opacity-50"
          :disabled="!selected.length" @click="apply">套用到选中 {{ selected.length }} 个文档</button>
        <button class="px-3 py-1.5 rounded-xl border" @click="validateAll">校验全部著录</button>
      </div>
    </div>

    <div class="border rounded-xl p-3">
      <div class="flex gap-2 items-center mb-2">
        <span class="font-medium text-sm">文档（{{ docs.length }}）</span>
        <button class="text-xs border rounded-lg px-2 py-1" @click="loadDocs">刷新</button>
        <button class="text-xs border rounded-lg px-2 py-1" @click="selected = docs.map(d => d.id)">全选</button>
      </div>
      <table class="w-full text-sm border-collapse">
        <thead><tr class="text-left border-b"><th class="py-1 w-8"></th><th>文件名</th><th>档号</th><th>著录</th></tr></thead>
        <tbody>
          <tr v-for="d in docs" :key="d.id" class="border-b">
            <td class="py-1"><input type="checkbox" :value="d.id" v-model="selected" /></td>
            <td class="pr-2">{{ d.fileName }}</td>
            <td class="pr-2">{{ (d.metadata && d.metadata.danghao) || d.archiveCode || '—' }}</td>
            <td class="text-xs text-ink-secondary">{{ d.metadata ? Object.entries(d.metadata).map(([k, v]) => `${labelOf(k)}=${v}`).join('；') : '未著录' }}</td>
          </tr>
        </tbody>
      </table>
    </div>

    <div v-if="issues.length" class="border border-red-200 rounded-xl p-3">
      <div class="font-medium text-sm text-red-600 mb-1">校验问题（{{ issues.length }}）</div>
      <div v-for="(it, i) in issues" :key="i" class="text-xs">
        {{ it.fileName || it.docId }} · {{ it.fieldLabel }}：{{ it.message }}
      </div>
    </div>
  </div>
</template>

<script setup>
import { computed, onMounted, ref } from 'vue'
import request from '@/utils/request'

const templates = ref([])
const templateId = ref('')
const current = ref(null)
const docs = ref([])
const selected = ref([])
const common = ref({})
const extractPattern = ref('{quanzongHao}-{muluHao}-{anjuanHao}-{jianHao}')
const overwrite = ref(false)
const issues = ref([])
const error = ref('')
const notice = ref('')

const labelOf = key => {
  const f = current.value && current.value.fields.find(x => x.key === key)
  return f ? f.label : key
}

async function loadTemplates(selectId) {
  const res = await request.get('/pdf/metadata/templates')
  templates.value = res.data
  templateId.value = selectId || (templates.value[0] && templates.value[0].id) || ''
  onTemplateChange()
}

function onTemplateChange() {
  const t = templates.value.find(x => x.id === templateId.value)
  current.value = t ? JSON.parse(JSON.stringify(t)) : null
  common.value = {}
}

function copyTemplate() {
  if (!current.value) return
  current.value = { ...JSON.parse(JSON.stringify(current.value)), id: '', builtin: false, name: current.value.name + ' 副本' }
  templateId.value = ''
}

function addField() {
  current.value.fields.push({ key: 'field' + (current.value.fields.length + 1), label: '新字段', type: 'TEXT', required: false, defaultValue: '', options: [] })
}

async function run(fn, okMsg) {
  error.value = ''
  notice.value = ''
  try {
    const r = await fn()
    if (okMsg) notice.value = okMsg
    return r
  } catch (e) {
    error.value = e.message || '操作失败'
    return null
  }
}

async function saveTemplate() {
  const saved = await run(async () => (await request.post('/pdf/metadata/templates', current.value)).data, '模板已保存')
  if (saved) loadTemplates(saved.id)
}

async function deleteTemplate() {
  await run(() => request.delete(`/pdf/metadata/templates/${templateId.value}`), '模板已删除')
  loadTemplates()
}

async function loadDocs() {
  const res = await request.get('/server/doc/list', { params: { pageNum: 1, pageSize: 200, folderId: 'ALL' } })
  docs.value = res.data.rows || []
}

async function apply() {
  const r = await run(async () => (await request.post('/pdf/metadata/apply', {
    templateId: templateId.value,
    docIds: selected.value,
    commonValues: common.value,
    extractPattern: extractPattern.value,
    overwrite: overwrite.value
  })).data)
  if (r) {
    notice.value = `已套用 ${r.applied} 个文档` + (r.skipped.length ? `；提取未匹配：${r.skipped.join('、')}` : '')
    issues.value = r.issues || []
    loadDocs()
  }
}

async function validateAll() {
  const r = await run(async () => (await request.post('/pdf/metadata/validate', { templateId: templateId.value })).data)
  if (r) {
    issues.value = r
    notice.value = r.length ? '' : '校验通过，无问题'
  }
}

async function exportCatalog(format) {
  const res = await request.get('/pdf/metadata/export', {
    params: { templateId: templateId.value, format }, responseType: 'blob'
  })
  const url = URL.createObjectURL(res.data)
  const a = document.createElement('a')
  a.href = url
  a.download = '档案目录.' + format
  a.click()
  URL.revokeObjectURL(url)
}

async function importCatalog(ev) {
  const file = ev.target.files[0]
  ev.target.value = ''
  if (!file) return
  const form = new FormData()
  form.append('file', file)
  const r = await run(async () => (await request.post('/pdf/metadata/import', form, {
    params: { templateId: templateId.value },
    headers: { 'Content-Type': 'multipart/form-data' }
  })).data)
  if (r) {
    notice.value = `导入匹配 ${r.matched} 条` + (r.unmatched.length ? `；未匹配 ${r.unmatched.length} 条` : '')
    issues.value = r.issues || []
    loadDocs()
  }
}

onMounted(() => { loadTemplates(); loadDocs() })
</script>
