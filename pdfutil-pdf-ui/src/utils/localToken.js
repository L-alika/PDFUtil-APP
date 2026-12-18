import axios from 'axios'

/**
 * 本机访问令牌（与后端 LocalAccessInterceptor 对应）
 *
 * 桌面单机模式后端默认仅监听回环地址且不要求令牌，前端无需配置。
 * 服务器部署配置了 PDFUTIL_LOCAL_TOKEN 时，使用者需输入同一令牌：
 * 令牌保存在 localStorage，并同步写入 cookie（img/window.open 的
 * stream-raw 等无法带自定义请求头的场景靠 cookie 携带）。
 */
const STORAGE_KEY = 'pdfutil_local_token'
export const TOKEN_HEADER = 'X-PDFUtil-Token'

export function getLocalToken() {
  try {
    return localStorage.getItem(STORAGE_KEY) || ''
  } catch {
    return ''
  }
}

export function applyLocalToken() {
  const token = getLocalToken()
  if (token) {
    // axios 默认头同时覆盖直接 import axios 的组件
    axios.defaults.headers.common[TOKEN_HEADER] = token
    document.cookie = `PDFUTIL_TOKEN=${encodeURIComponent(token)}; path=/api; SameSite=Strict`
  } else {
    delete axios.defaults.headers.common[TOKEN_HEADER]
  }
  return token
}

export function saveLocalToken(token) {
  try {
    if (token) {
      localStorage.setItem(STORAGE_KEY, token)
    } else {
      localStorage.removeItem(STORAGE_KEY)
    }
  } catch {
    // localStorage 不可用时忽略，令牌仅本次会话有效性由 cookie 决定
  }
  return applyLocalToken()
}

let prompted = false

/**
 * 收到 401 时提示输入访问令牌（同一页面只弹一次，避免请求风暴反复弹窗）。
 * 返回 true 表示已保存新令牌，调用方应刷新页面或重试。
 */
export function promptLocalToken() {
  if (prompted) return false
  prompted = true
  const token = window.prompt('服务器已启用访问令牌，请输入 PDFUTIL_LOCAL_TOKEN：')
  if (token && token.trim()) {
    saveLocalToken(token.trim())
    return true
  }
  return false
}
