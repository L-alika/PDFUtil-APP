<template>
  <div class="flex-1 p-6 overflow-y-auto">
    <div class="flex items-center justify-between mb-4">
      <div>
        <h1 class="text-[20px] font-bold text-ink-primary">批量任务中心</h1>
        <p class="text-[13px] text-ink-secondary">目录批量转换自动建任务；应用重启后未完成任务可继续，已成功文件自动跳过。</p>
      </div>
      <el-button @click="load">刷新</el-button>
    </div>

    <el-empty v-if="!tasks.length" description="暂无批量任务" />

    <div v-for="t in tasks" :key="t.id" class="bg-white rounded-2xl border border-canvas-border p-4 mb-3">
      <div class="flex items-center justify-between gap-3">
        <div class="min-w-0">
          <div class="font-semibold text-ink-primary truncate">{{ t.name }}</div>
          <div class="text-[12px] text-ink-muted truncate">{{ t.inputDir }} → {{ t.outputDir }}</div>
        </div>
        <el-tag>{{ statusText(t.status) }}</el-tag>
      </div>
      <el-progress :percentage="t.progress" class="mt-3" />
      <div class="flex items-center justify-between mt-2">
        <span class="text-[12px] text-ink-secondary">
          共 {{ t.total }} · 成功 {{ t.success }} · 失败 {{ t.failed }} · 待处理 {{ t.pending }}
        </span>
        <span class="flex gap-2">
          <el-button size="small" @click="showDetail(t)">详情</el-button>
          <el-button v-if="t.status === 'RUNNING' || t.status === 'QUEUED'" size="small" type="warning" @click="act(pauseBatchTask, t)">暂停</el-button>
          <el-button v-if="(t.status === 'PAUSED' || t.status === 'CANCELLED') && t.pending > 0" size="small" type="success" @click="act(resumeBatchTask, t)">继续</el-button>
          <el-button v-if="t.failed > 0 && t.status !== 'RUNNING' && t.status !== 'QUEUED'" size="small" type="primary" @click="act(retryFailedBatchTask, t)">重试失败</el-button>
          <el-button v-if="['RUNNING', 'QUEUED', 'PAUSED'].includes(t.status)" size="small" type="danger" plain @click="act(cancelBatchTask, t)">取消</el-button>
          <el-button v-if="t.status !== 'RUNNING' && t.status !== 'QUEUED'" size="small" @click="remove(t)">删除记录</el-button>
        </span>
      </div>
    </div>

    <el-dialog v-model="detailVisible" :title="detail ? detail.name : '任务详情'" width="720px">
      <el-table :data="detail ? detail.files : []" max-height="420">
        <el-table-column prop="name" label="文件" min-width="200" show-overflow-tooltip />
        <el-table-column label="状态" width="110">
          <template #default="{ row }">{{ fileStatusText(row.status) }}{{ row.attempts > 1 ? ` · 第${row.attempts}次` : '' }}</template>
        </el-table-column>
        <el-table-column label="失败原因 / 输出路径" min-width="260">
          <template #default="{ row }">
            <span v-if="row.error" class="text-red-500">{{ row.error }}</span>
            <span v-else class="text-ink-muted">{{ row.outputPath || '' }}</span>
          </template>
        </el-table-column>
      </el-table>
    </el-dialog>
  </div>
</template>

<script setup>
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  listBatchTasks, getBatchTask, pauseBatchTask, resumeBatchTask,
  cancelBatchTask, retryFailedBatchTask, deleteBatchTask
} from '@/api/batchTask'

const tasks = ref([])
const detail = ref(null)
const detailVisible = ref(false)
let timer = null

const STATUS = {
  QUEUED: '排队中', RUNNING: '处理中', PAUSED: '已暂停',
  COMPLETED: '已完成', COMPLETED_WITH_FAILURES: '完成（有失败）', CANCELLED: '已取消'
}
const FILE_STATUS = { PENDING: '待处理', RUNNING: '处理中', SUCCESS: '成功', FAILED: '失败' }
const statusText = (s) => STATUS[s] || s
const fileStatusText = (s) => FILE_STATUS[s] || s

async function load() {
  try {
    const res = await listBatchTasks()
    tasks.value = res.data || []
  } catch (e) {
    // request 拦截器已提示
  }
}

async function act(fn, t) {
  try {
    await fn(t.id)
    ElMessage.success('操作成功')
    load()
  } catch (e) { /* 已提示 */ }
}

async function remove(t) {
  try {
    await ElMessageBox.confirm('删除这条任务记录？已转换的文件不受影响。', '确认', { type: 'warning' })
    await deleteBatchTask(t.id)
    ElMessage.success('已删除')
    load()
  } catch (e) { /* 取消或已提示 */ }
}

async function showDetail(t) {
  const res = await getBatchTask(t.id)
  detail.value = res.data
  detailVisible.value = true
}

onMounted(() => {
  load()
  timer = setInterval(load, 2000)
})
onBeforeUnmount(() => clearInterval(timer))
</script>
