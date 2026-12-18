import axios from 'axios'
import { ElMessage } from 'element-plus'
import NProgress from 'nprogress'
import 'nprogress/nprogress.css'
import { promptLocalToken, getLocalToken, TOKEN_HEADER } from '@/utils/localToken'

// 创建axios实例
const service = axios.create({
  baseURL: '/api',
  timeout: 30000  // 默认30秒超时（文件上传接口单独配置）
})

// 请求拦截器
service.interceptors.request.use(
  config => {
    NProgress.start()
    const token = getLocalToken()
    if (token) {
      config.headers[TOKEN_HEADER] = token
    }
    return config
  },
  error => {
    NProgress.done()
    console.error(error)
    return Promise.reject(error)
  }
)

// 响应拦截器
service.interceptors.response.use(
  response => {
    NProgress.done()
    const res = response.data

    // 如果响应的是文件流，直接返回
    if (response.config.responseType === 'blob') {
      return response
    }

    // 业务状态码判断
    if (res.code === 0 || res.code === 200) {
      return res
    } else {
      ElMessage.error(res.msg || '请求失败')
      return Promise.reject(new Error(res.msg || '请求失败'))
    }
  },
  error => {
    NProgress.done()
    console.error('请求错误', error)

    if (error.response) {
      switch (error.response.status) {
        case 401:
          // 服务器启用了访问令牌：提示输入并保存，刷新后生效
          if (promptLocalToken()) {
            ElMessage.success('访问令牌已保存，正在刷新页面')
            setTimeout(() => window.location.reload(), 500)
          } else {
            ElMessage.error('未授权：缺少或无效的访问令牌')
          }
          break
        case 403:
          ElMessage.error('拒绝访问')
          break
        case 404:
          ElMessage.error('请求的资源不存在')
          break
        case 500:
          ElMessage.error('服务器内部错误')
          break
        default:
          ElMessage.error(error.response.data.msg || '网络错误')
      }
    } else {
      ElMessage.error('网络连接失败')
    }

    return Promise.reject(error)
  }
)

export default service
