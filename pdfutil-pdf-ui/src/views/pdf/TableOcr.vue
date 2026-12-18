<template>
  <div class="p-6 space-y-4">
    <h2 class="text-lg font-bold">表格识别转 Excel</h2>
    <p class="text-sm text-ink-secondary">图片/PDF 页 OCR 行框按坐标聚类成表格，预览可编辑后导出 xlsx/csv。合并单元格会被拆到首列，跨页表格逐页成 sheet，严重倾斜请先校正。</p>
    <textarea v-model="filesText" rows="3" class="w-full border rounded-xl px-3 py-2 text-sm" placeholder="输入图片/PDF 文件路径，每行一个（批量最多 50 个）"></textarea>
    <div class="flex flex-wrap gap-3 items-center text-sm">
      <button class="px-4 py-2 rounded-xl bg-brand-50 text-brand-600 border border-brand-100" :disabled="loading" @click="recognize">{{ loading ? '识别中…' : '开始识别' }}</button>
      <input v-model="outputDir" class="flex-1 min-w-48 border rounded-xl px-3 py-2" placeholder="导出目录" />
      <input v-model="fileName" class="w-40 border rounded-xl px-3 py-2" placeholder="文件名" />
      <select v-model="format" class="border rounded-xl px-3 py-2"><option value="xlsx">Excel</option><option value="csv">CSV</option></select>
      <label><input type="checkbox" v-model="headerBold" />首行加粗</label>
      <label><input type="checkbox" v-model="mergeSheets" />合并为一个表</label>
      <button class="px-4 py-2 rounded-xl border" :disabled="!sheets.length || exporting" @click="exportFile">导出</button>
    </div>
    <p v-if="message" class="text-sm">{{ message }}</p>
    <div v-for="(sheet, si) in sheets" :key="si" class="space-y-2">
      <div class="flex items-center gap-2 text-sm">
        <input v-model="sheet.name" class="border rounded-lg px-2 py-1 font-medium" />
        <button class="border rounded-lg px-2 py-1" @click="addRow(si)">加行</button>
        <button class="border rounded-lg px-2 py-1" @click="addCol(si)">加列</button>
        <button class="border rounded-lg px-2 py-1" @click="sheets.splice(si, 1)">删此表</button>
      </div>
      <div class="overflow-auto border rounded-xl">
        <table class="text-sm">
          <tbody>
            <tr v-for="(row, ri) in sheet.rows" :key="ri">
              <td v-for="(cell, ci) in row" :key="ci" class="border p-0">
                <input v-model="sheet.rows[ri][ci]" class="px-2 py-1 min-w-24 w-full outline-none" :class="ri === 0 && headerBold ? 'font-bold' : ''" />
              </td>
              <td class="border px-1"><button title="删行" @click="sheet.rows.splice(ri, 1)">✕</button></td>
            </tr>
            <tr v-if="sheet.rows.length">
              <td v-for="(_, ci) in sheet.rows[0]" :key="ci" class="border px-1 text-center"><button title="删列" @click="removeCol(si, ci)">✕</button></td>
              <td class="border"></td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>
  </div>
</template>

<script setup>
import { ref } from 'vue'
import request from '@/utils/request'

const filesText = ref('')
const outputDir = ref('')
const fileName = ref('table-ocr')
const format = ref('xlsx')
const headerBold = ref(true)
const mergeSheets = ref(false)
const sheets = ref([])
const loading = ref(false)
const exporting = ref(false)
const message = ref('')

async function recognize() {
  const paths = filesText.value.split('\n').map(s => s.trim()).filter(Boolean)
  if (!paths.length) { message.value = '请先填文件路径'; return }
  loading.value = true
  message.value = paths.length > 1 ? `批量识别 ${paths.length} 个文件，页数多时可能需要数分钟，请勿重复点击` : '识别中，页数多时可能需要数分钟'
  try {
    // 后端单文件 OCR 超时至少 300 秒（按页数放大），前端不能用共享的 30 秒超时，
    // 否则批量/多页识别超过 30 秒就报失败、拿不到结果。与校对台一致给 30 分钟。
    const res = await request.post('/pdf/table/recognize', { paths }, { timeout: 1800000 })
    const results = res.data?.results || res.results || []
    sheets.value = []
    const errors = []
    for (const r of results) {
      if (r.success) sheets.value.push(...(r.sheets || []))
      else errors.push(`${r.path}: ${r.error}`)
    }
    message.value = `识别完成 ${sheets.value.length} 个表` + (errors.length ? `；失败：${errors.join('；')}` : '')
  } catch (e) {
    message.value = '识别失败：' + (e.message || e)
  } finally {
    loading.value = false
  }
}

async function exportFile() {
  if (!outputDir.value.trim()) { message.value = '请填导出目录'; return }
  exporting.value = true
  try {
    const res = await request.post('/pdf/table/export', {
      outputDir: outputDir.value.trim(), fileName: fileName.value, format: format.value,
      headerBold: headerBold.value, mergeSheets: mergeSheets.value, sheets: sheets.value
    })
    const data = res.data || res
    message.value = '已导出：' + data.outputPath
  } catch (e) {
    message.value = '导出失败：' + (e.message || e)
  } finally {
    exporting.value = false
  }
}

function addRow(si) {
  const cols = sheets.value[si].rows[0]?.length || 1
  sheets.value[si].rows.push(Array(cols).fill(''))
}
function addCol(si) {
  for (const row of sheets.value[si].rows) row.push('')
  if (!sheets.value[si].rows.length) sheets.value[si].rows.push([''])
}
function removeCol(si, ci) {
  for (const row of sheets.value[si].rows) row.splice(ci, 1)
}
</script>
