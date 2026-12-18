import request from '@/utils/request'

/** 批量任务中心 API（/api/pdf/tasks/**，受本机访问令牌保护） */
export function listBatchTasks() {
  return request({ url: '/pdf/tasks', method: 'get' })
}

export function getBatchTask(id) {
  return request({ url: `/pdf/tasks/${id}`, method: 'get' })
}

export function pauseBatchTask(id) {
  return request({ url: `/pdf/tasks/${id}/pause`, method: 'post' })
}

export function resumeBatchTask(id) {
  return request({ url: `/pdf/tasks/${id}/resume`, method: 'post' })
}

export function cancelBatchTask(id) {
  return request({ url: `/pdf/tasks/${id}/cancel`, method: 'post' })
}

export function retryFailedBatchTask(id) {
  return request({ url: `/pdf/tasks/${id}/retry-failed`, method: 'post' })
}

export function deleteBatchTask(id) {
  return request({ url: `/pdf/tasks/${id}`, method: 'delete' })
}
