<template>
  <div class="p-6 space-y-4">
    <h2 class="text-lg font-bold">PDF 工具箱</h2>
    <p class="text-sm text-ink-secondary">压缩、加密/解密、水印、页码、书签、页面操作。输出为新文件，不覆盖源文件；多文件套同一操作，单文件失败不中断。</p>
    <div class="flex flex-wrap gap-2">
      <button v-for="t in tools" :key="t.value" class="px-3 py-1.5 rounded-full border text-sm"
        :class="op === t.value ? 'bg-brand-50 text-brand-600 border-brand-100' : ''" @click="op = t.value">{{ t.label }}</button>
    </div>
    <div class="space-y-2">
      <textarea v-model="filesText" rows="3" class="w-full border rounded-xl px-3 py-2 text-sm" placeholder="输入 PDF 文件路径，每行一个；或在下方填目录批量处理"></textarea>
      <div class="flex gap-2">
        <input v-model="inputDir" class="flex-1 border rounded-xl px-3 py-2 text-sm" placeholder="或输入目录（递归收集 PDF）" />
        <input v-model="outputDir" class="flex-1 border rounded-xl px-3 py-2 text-sm" placeholder="输出目录（空=源文件同目录）" />
        <input v-model="password" type="password" class="w-48 border rounded-xl px-3 py-2 text-sm" placeholder="打开密码（如已加密）" />
      </div>
    </div>
    <div class="flex flex-wrap gap-3 items-center text-sm">
      <template v-if="op === 'compress'">
        <label>目标 DPI <input v-model.number="targetDpi" type="number" class="w-20 border rounded-lg px-2 py-1" /></label>
        <label>JPEG 质量 <input v-model.number="jpegQuality" type="number" step="0.05" min="0.1" max="1" class="w-20 border rounded-lg px-2 py-1" /></label>
      </template>
      <template v-if="op === 'encrypt'">
        <input v-model="userPassword" type="password" class="border rounded-lg px-2 py-1" placeholder="打开密码" />
        <label><input type="checkbox" v-model="allowPrint" />允许打印</label>
        <label><input type="checkbox" v-model="allowCopy" />允许复制</label>
        <label><input type="checkbox" v-model="allowModify" />允许编辑</label>
      </template>
      <template v-if="op === 'watermark'">
        <input v-model="watermarkText" class="border rounded-lg px-2 py-1" placeholder="水印文字" />
        <label>字号 <input v-model.number="watermarkFontSize" type="number" class="w-16 border rounded-lg px-2 py-1" /></label>
        <label>透明度 <input v-model.number="watermarkOpacity" type="number" step="0.05" min="0.05" max="1" class="w-16 border rounded-lg px-2 py-1" /></label>
        <label>角度 <input v-model.number="watermarkAngle" type="number" class="w-16 border rounded-lg px-2 py-1" /></label>
        <input v-model="watermarkColor" type="color" />
        <label><input type="checkbox" v-model="watermarkTile" />平铺</label>
      </template>
      <template v-if="op === 'pagenumber'">
        <select v-model="pageNumberPosition" class="border rounded-lg px-2 py-1">
          <option value="bottom-center">底部居中</option><option value="bottom-left">底部左</option>
          <option value="bottom-right">底部右</option><option value="top-center">顶部居中</option>
          <option value="top-left">顶部左</option><option value="top-right">顶部右</option>
        </select>
        <label>起始页 <input v-model.number="pageNumberStart" type="number" class="w-16 border rounded-lg px-2 py-1" /></label>
        <input v-model="pageNumberFormat" class="border rounded-lg px-2 py-1" placeholder="第{X}页/共{Y}页" />
      </template>
      <template v-if="op === 'bookmarks'">
        <textarea v-model="bookmarksText" rows="3" class="w-full border rounded-xl px-3 py-2" placeholder="每行一条书签：标题 页码，如 第一章 1"></textarea>
        <label><input type="checkbox" v-model="keepExistingBookmarks" />保留已有书签</label>
        <label><input type="checkbox" v-model="clearBookmarks" />删除全部书签</label>
      </template>
      <template v-if="['rotate','delete-pages','extract-pages','reorder'].includes(op)">
        <input v-model="pages" class="border rounded-lg px-2 py-1 w-64" :placeholder="op === 'reorder' ? '新顺序如 3,1,2,4-' : '页码如 1,3,5-8（旋转空=全部）'" />
        <select v-if="op === 'rotate'" v-model.number="rotateDegrees" class="border rounded-lg px-2 py-1">
          <option :value="90">90°</option><option :value="180">180°</option><option :value="270">270°</option>
        </select>
      </template>
      <button class="px-4 py-2 rounded-xl bg-brand-600 text-white disabled:opacity-50" :disabled="running" @click="run">
        {{ running ? '处理中…' : '执行' }}
      </button>
    </div>
    <div v-if="error" class="text-sm text-red-600">{{ error }}</div>
    <table v-if="result" class="w-full text-sm border-collapse">
      <thead><tr class="text-left border-b"><th class="py-2">文件</th><th>结果</th><th>大小</th><th>输出/说明</th></tr></thead>
      <tbody>
        <tr v-for="(r, i) in result.results" :key="i" class="border-b align-top">
          <td class="py-2 pr-2">{{ r.fileName }}</td>
          <td :class="r.success ? 'text-green-600' : 'text-red-600'">{{ r.success ? '成功' : '失败' }}</td>
          <td>{{ fmt(r.inputSize) }}<span v-if="r.success"> → {{ fmt(r.outputSize) }}</span></td>
          <td class="break-all text-xs">{{ r.success ? r.outputPath : r.message }}<span v-if="r.success && r.message" class="text-ink-muted">（{{ r.message }}）</span></td>
        </tr>
      </tbody>
    </table>
  </div>
</template>

<script setup>
import { ref } from 'vue'
import request from '@/utils/request'

const tools = [
  { value: 'compress', label: '压缩' }, { value: 'encrypt', label: '加密' },
  { value: 'decrypt', label: '解密' }, { value: 'watermark', label: '水印' },
  { value: 'pagenumber', label: '页码' }, { value: 'bookmarks', label: '书签' },
  { value: 'rotate', label: '旋转' }, { value: 'delete-pages', label: '删除页' },
  { value: 'extract-pages', label: '提取页' }, { value: 'reorder', label: '调整顺序' }
]
const op = ref('compress')
const filesText = ref(''); const inputDir = ref(''); const outputDir = ref(''); const password = ref('')
const targetDpi = ref(150); const jpegQuality = ref(0.75)
const userPassword = ref(''); const allowPrint = ref(true); const allowCopy = ref(false); const allowModify = ref(false)
const watermarkText = ref(''); const watermarkFontSize = ref(36); const watermarkOpacity = ref(0.25)
const watermarkAngle = ref(45); const watermarkColor = ref('#888888'); const watermarkTile = ref(false)
const pageNumberPosition = ref('bottom-center'); const pageNumberStart = ref(1); const pageNumberFormat = ref('第{X}页/共{Y}页')
const bookmarksText = ref(''); const keepExistingBookmarks = ref(false); const clearBookmarks = ref(false)
const pages = ref(''); const rotateDegrees = ref(90)
const running = ref(false); const error = ref(''); const result = ref(null)

const fmt = n => !n ? '-' : n > 1048576 ? (n / 1048576).toFixed(2) + ' MB' : (n / 1024).toFixed(1) + ' KB'

async function run() {
  error.value = ''; running.value = true; result.value = null
  const bookmarks = bookmarksText.value.split('\n').map(l => l.trim()).filter(Boolean).map(l => {
    const m = l.match(/^(.*?)\s+(\d+)$/)
    return m ? { title: m[1], page: Number(m[2]) } : { title: l, page: 1 }
  })
  try {
    const res = await request.post('/pdf/toolbox/execute', {
      operation: op.value,
      files: filesText.value.split('\n').map(s => s.trim()).filter(Boolean),
      inputDir: inputDir.value || null, outputDir: outputDir.value || null,
      password: password.value || null,
      targetDpi: targetDpi.value, jpegQuality: jpegQuality.value,
      userPassword: userPassword.value || null, allowPrint: allowPrint.value,
      allowCopy: allowCopy.value, allowModify: allowModify.value,
      watermarkText: watermarkText.value, watermarkFontSize: watermarkFontSize.value,
      watermarkOpacity: watermarkOpacity.value, watermarkAngle: watermarkAngle.value,
      watermarkColor: watermarkColor.value, watermarkTile: watermarkTile.value,
      pageNumberPosition: pageNumberPosition.value, pageNumberStart: pageNumberStart.value,
      pageNumberFormat: pageNumberFormat.value,
      bookmarks, keepExistingBookmarks: keepExistingBookmarks.value, clearBookmarks: clearBookmarks.value,
      pages: pages.value || null, rotateDegrees: rotateDegrees.value
    })
    result.value = res.data
  } catch (e) {
    error.value = e.message || '执行失败'
  } finally { running.value = false }
}
</script>
