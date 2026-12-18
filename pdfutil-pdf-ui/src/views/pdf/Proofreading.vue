<template>
  <div class="flex-1 p-6 space-y-4">
    <div class="flex items-center justify-between flex-wrap gap-3">
      <div>
        <h1 class="text-[20px] font-bold text-ink-primary">OCR 校对台</h1>
        <p class="text-[12px] text-ink-secondary">左原图右文本逐行校对，低置信度行标色；保存后可按原坐标重建双层 PDF 文本层</p>
      </div>
      <div class="flex items-center gap-2 flex-wrap">
        <select v-model="docId" class="px-3 py-2 rounded-xl border border-canvas-border text-[13px] bg-white" @change="loadProof">
          <option value="">选择文档…</option>
          <option v-for="doc in docs" :key="doc.id" :value="doc.id">{{ doc.fileName }}</option>
        </select>
        <button type="button" class="px-3 py-2 rounded-xl border border-canvas-border text-[13px] bg-white cursor-pointer" :disabled="!docId || busy" @click="reOcr(-1)">整档重新 OCR</button>
        <button type="button" class="px-3 py-2 rounded-xl border border-canvas-border text-[13px] bg-white cursor-pointer" :disabled="!proof || busy" @click="reOcr(pageIndex)">本页重新 OCR</button>
        <button type="button" class="px-3 py-2 rounded-xl bg-brand-500 hover:bg-brand-600 text-white text-[13px] cursor-pointer" :disabled="!proof || busy" @click="save">保存修正</button>
        <button type="button" class="px-3 py-2 rounded-xl border border-canvas-border text-[13px] bg-white cursor-pointer" :disabled="!proof || busy" @click="rebuild('new')">重建为新文件</button>
        <button type="button" class="px-3 py-2 rounded-xl border border-red-200 text-red-600 text-[13px] bg-white cursor-pointer" :disabled="!proof || busy" @click="rebuild('overwrite')">备份后覆盖原文件</button>
      </div>
    </div>

    <p v-if="message" class="text-[13px] text-ink-secondary">{{ message }}</p>
    <div v-if="docId && !proof && !busy" class="bg-white rounded-2xl border border-canvas-border p-6 text-[13px] text-ink-secondary">
      该文档尚无 OCR 校对数据（转换时生成的 sidecar 不存在，可能是老文档）。点「整档重新 OCR」生成。
    </div>

    <template v-if="proof">
      <div class="flex items-center gap-3 text-[13px]">
        <button type="button" class="px-2 py-1 rounded-lg border border-canvas-border bg-white cursor-pointer" :disabled="pageIndex <= 0" @click="pageIndex--">上一页</button>
        <span>第 {{ pageIndex + 1 }} / {{ proof.pages.length }} 页</span>
        <button type="button" class="px-2 py-1 rounded-lg border border-canvas-border bg-white cursor-pointer" :disabled="pageIndex >= proof.pages.length - 1" @click="pageIndex++">下一页</button>
        <span class="text-ink-muted">已校对 {{ checkedCount }} / {{ totalLines }} 行 · 低置信 {{ lowCount }} 行 · DPI {{ proof.sourceDpi }}</span>
        <label class="flex items-center gap-1 cursor-pointer"><input v-model="onlyLow" type="checkbox"> 只看低置信/未校对</label>
      </div>

      <div class="grid grid-cols-2 gap-4 items-start">
        <!-- 左：页面图 + 行框叠加（百分比定位，与显示缩放无关） -->
        <div class="relative bg-white rounded-2xl border border-canvas-border overflow-hidden">
          <img v-if="pageImageUrl" :src="pageImageUrl" alt="页面原图" class="w-full block">
          <p v-else class="p-6 text-[13px] text-ink-secondary">页面图加载中或渲染失败，可点本页重新 OCR 后重试。</p>
          <div
            v-for="line in currentPage.lines"
            :key="line.id"
            class="absolute border cursor-pointer"
            :class="boxClass(line)"
            :style="boxStyle(line)"
            :title="line.text"
            @click="selectLine(line.id)"
          ></div>
        </div>

        <!-- 右：文本行列表 -->
        <div class="bg-white rounded-2xl border border-canvas-border divide-y divide-canvas-border max-h-[75vh] overflow-auto">
          <div
            v-for="line in visibleLines"
            :key="line.id"
            :ref="el => lineRefs[line.id] = el"
            class="p-2.5 flex items-start gap-2"
            :class="{ 'bg-brand-50': line.id === activeLineId }"
            @click="activeLineId = line.id"
          >
            <span class="text-[11px] font-mono px-1.5 py-0.5 rounded shrink-0" :class="confClass(line)">{{ confLabel(line) }}</span>
            <textarea
              v-model="line.text"
              rows="1"
              class="flex-1 text-[13px] px-2 py-1 rounded-lg border border-canvas-border resize-y"
              :class="{ 'border-amber-300 bg-amber-50': isLow(line) && !line.checked }"
              @focus="activeLineId = line.id"
            ></textarea>
            <label class="text-[12px] flex items-center gap-1 shrink-0 cursor-pointer" title="标记已校对">
              <input v-model="line.checked" type="checkbox"> 已校对
            </label>
          </div>
          <p v-if="!visibleLines.length" class="p-4 text-[13px] text-ink-secondary">本页无符合条件的文本行。</p>
        </div>
      </div>
    </template>
  </div>
</template>

<script setup>
import { ref, computed, watch, onMounted, onBeforeUnmount } from 'vue'
import { useRoute } from 'vue-router'
import axios from 'axios'
import { ElMessage, ElMessageBox } from 'element-plus'

// 低置信阈值与后端 pdfutil.pdf.proofreading.lowConfidenceThreshold 默认一致
const LOW_THRESHOLD = 0.85
const VERY_LOW = 0.7

const route = useRoute()
const docs = ref([])
const docId = ref(route.query.docId || '')
const proof = ref(null)
const pageIndex = ref(0)
const activeLineId = ref('')
const onlyLow = ref(false)
const busy = ref(false)
const message = ref('')
const pageImageUrl = ref('')
const lineRefs = {}

const currentPage = computed(() => proof.value?.pages?.[pageIndex.value] || { lines: [], imageWidth: 1, imageHeight: 1 })
const totalLines = computed(() => proof.value?.pages?.reduce((n, p) => n + p.lines.length, 0) || 0)
const checkedCount = computed(() => proof.value?.pages?.reduce((n, p) => n + p.lines.filter(l => l.checked).length, 0) || 0)
const lowCount = computed(() => proof.value?.pages?.reduce((n, p) => n + p.lines.filter(l => isLow(l)).length, 0) || 0)
const visibleLines = computed(() => onlyLow.value
  ? currentPage.value.lines.filter(l => isLow(l) || !l.checked)
  : currentPage.value.lines)

function isLow(line) {
  return line.confidence == null || line.confidence < LOW_THRESHOLD
}
function confLabel(line) {
  return line.confidence == null ? '未知' : Math.round(line.confidence * 100) + '%'
}
function confClass(line) {
  if (line.confidence == null) return 'bg-slate-100 text-slate-500'
  if (line.confidence < VERY_LOW) return 'bg-red-100 text-red-600'
  if (line.confidence < LOW_THRESHOLD) return 'bg-amber-100 text-amber-700'
  return 'bg-emerald-50 text-emerald-600'
}
function boxClass(line) {
  if (line.id === activeLineId.value) return 'border-brand-500 bg-brand-500/10 border-2'
  if (isLow(line) && !line.checked) return 'border-amber-400 bg-amber-400/10'
  return 'border-emerald-400/60'
}
// bbox 为 OCR 像素坐标（左上原点），百分比定位与图片显示尺寸无关
function boxStyle(line) {
  const [minX, minY, maxX, maxY] = line.bbox
  const w = currentPage.value.imageWidth || 1
  const h = currentPage.value.imageHeight || 1
  return {
    left: (minX * 100 / w) + '%',
    top: (minY * 100 / h) + '%',
    width: ((maxX - minX) * 100 / w) + '%',
    height: ((maxY - minY) * 100 / h) + '%'
  }
}
function selectLine(id) {
  activeLineId.value = id
  lineRefs[id]?.scrollIntoView({ block: 'center', behavior: 'smooth' })
}

// 后端 AjaxResult 业务失败也返回 HTTP 200（code=500），裸 axios 不进 catch，
// 必须查 code 再更新状态/报成功，否则会把缺失的 data 赋给 proof 并丢弃编辑
function unwrap(resp) {
  const body = resp.data
  if (!body || (body.code !== 0 && body.code !== 200)) {
    throw new Error(body?.msg || '请求失败')
  }
  return body.data
}
function errMsg(e) {
  return e.response?.data?.msg || e.message
}

async function loadDocs() {
  try {
    const resp = await axios.get('/api/server/doc/list', { params: { pageNum: 1, pageSize: 100 } })
    docs.value = unwrap(resp)?.rows || []
  } catch (e) {
    message.value = '文档列表加载失败：' + errMsg(e)
  }
}

async function loadProof() {
  proof.value = null
  pageIndex.value = 0
  if (!docId.value) return
  busy.value = true
  message.value = ''
  try {
    const resp = await axios.get(`/api/server/doc/proofreading/${encodeURIComponent(docId.value)}`)
    const data = unwrap(resp)
    if (data?.hasData) {
      proof.value = data.proof
    }
  } catch (e) {
    message.value = '校对数据加载失败：' + errMsg(e)
  } finally {
    busy.value = false
  }
}

async function loadPageImage() {
  if (pageImageUrl.value) URL.revokeObjectURL(pageImageUrl.value)
  pageImageUrl.value = ''
  if (!docId.value || !proof.value) return
  try {
    const resp = await axios.get(
      `/api/server/doc/proofreading/${encodeURIComponent(docId.value)}/page-image/${pageIndex.value}`,
      { params: { dpi: proof.value.sourceDpi || 0 }, responseType: 'blob' })
    if (resp.data?.type && !resp.data.type.startsWith('image/')) {
      throw new Error('页面图渲染失败')
    }
    pageImageUrl.value = URL.createObjectURL(resp.data)
  } catch {
    message.value = '页面图渲染失败，文本行仍可校对。'
  }
}
watch([proof, pageIndex], loadPageImage)
onBeforeUnmount(() => { if (pageImageUrl.value) URL.revokeObjectURL(pageImageUrl.value) })

async function reOcr(page) {
  busy.value = true
  message.value = page >= 0 ? '本页重新 OCR 中…' : '整档重新 OCR 中，页数多时需等待…'
  try {
    const resp = await axios.post(
      `/api/server/doc/proofreading/${encodeURIComponent(docId.value)}/re-ocr`,
      null, { params: { pageIndex: page }, timeout: 1800000 })
    // 失败时 unwrap 抛错，proof 保持原编辑不被清空
    proof.value = unwrap(resp)
    message.value = 'OCR 完成。注意：重新 OCR 会覆盖已有修正。'
  } catch (e) {
    ElMessage.error('重新 OCR 失败：' + errMsg(e))
    message.value = ''
  } finally {
    busy.value = false
  }
}

// 保存核心：成功才用服务端数据刷新 proof，失败抛错且保留本地编辑
async function doSave() {
  const resp = await axios.put(`/api/server/doc/proofreading/${encodeURIComponent(docId.value)}`, {
    baseUpdatedAt: proof.value.updatedAt,
    pages: proof.value.pages.map(p => ({
      pageIndex: p.pageIndex,
      lines: p.lines.map(l => ({ id: l.id, text: l.text, checked: l.checked }))
    }))
  })
  proof.value = unwrap(resp)
}

// 明确返回成功/失败，调用方（rebuild）据此决定是否继续
async function save() {
  busy.value = true
  try {
    await doSave()
    ElMessage.success('修正已保存')
    return true
  } catch (e) {
    ElMessage.error('保存失败：' + errMsg(e))
    return false
  } finally {
    busy.value = false
  }
}

async function rebuild(mode) {
  if (mode === 'overwrite') {
    try {
      await ElMessageBox.confirm('将备份原文件后覆盖，确定继续？', '重建双层 PDF', { type: 'warning' })
    } catch { return }
  }
  busy.value = true
  message.value = '保存修正中…'
  try {
    // 保存失败必须中止，不能用旧 sidecar 重建并报成功
    try {
      await doSave()
    } catch (e) {
      ElMessage.error('保存失败，已中止重建：' + errMsg(e))
      message.value = ''
      return
    }
    message.value = '重建双层 PDF 中…'
    const resp = await axios.post(
      `/api/server/doc/proofreading/${encodeURIComponent(docId.value)}/rebuild`,
      { mode }, { timeout: 1800000 })
    const data = unwrap(resp)
    ElMessage.success('重建完成：' + data.fileName +
      (mode === 'new' ? '，已存入文档库，可在文档列表预览/下载' : ''))
    message.value = ''
    if (mode === 'new') loadDocs()
  } catch (e) {
    ElMessage.error('重建失败：' + errMsg(e))
    message.value = ''
  } finally {
    busy.value = false
  }
}

onMounted(async () => {
  await loadDocs()
  if (docId.value) loadProof()
})
</script>
