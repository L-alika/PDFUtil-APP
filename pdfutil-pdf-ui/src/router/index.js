import { createRouter, createWebHistory } from 'vue-router'
import NProgress from 'nprogress'
import 'nprogress/nprogress.css'

// 配置NProgress
NProgress.configure({
  showSpinner: false,
  trickleSpeed: 200,
  minimum: 0.3,
  easing: 'ease',
  speed: 500
})

const routes = [
  {
    path: '/',
    redirect: '/pdf/files'
  },
  {
    path: '/pdf',
    component: () => import('@/views/pdf/Layout.vue'),
    redirect: '/pdf/files',
    children: [
      {
        path: 'files',
        name: 'Files',
        component: () => import('@/views/pdf/FileManager.vue'),
        meta: { title: '文档管理' }
      },
      {
        path: 'tasks',
        name: 'BatchTasks',
        component: () => import('@/views/pdf/BatchTasks.vue'),
        meta: { title: '批量任务中心' }
      },
      {
        path: 'proofreading',
        name: 'Proofreading',
        component: () => import('@/views/pdf/Proofreading.vue'),
        meta: { title: 'OCR 校对台' }
      },
      {
        path: 'search',
        name: 'Search',
        component: () => import('@/views/pdf/Search.vue'),
        meta: { title: '全文检索' }
      },
      {
        path: 'qc',
        name: 'PreflightQc',
        component: () => import('@/views/pdf/Qc.vue'),
        meta: { title: '转换前质检' }
      },
      {
        path: 'metadata',
        name: 'MetadataTemplates',
        component: () => import('@/views/pdf/Metadata.vue'),
        meta: { title: '档案元数据模板' }
      },
      {
        path: 'toolbox',
        name: 'PdfToolbox',
        component: () => import('@/views/pdf/Toolbox.vue'),
        meta: { title: 'PDF 工具箱' }
      },
      {
        path: 'table-ocr',
        name: 'TableOcr',
        component: () => import('@/views/pdf/TableOcr.vue'),
        meta: { title: '表格识别' }
      },
      {
        path: 'classify',
        name: 'SmartClassify',
        component: () => import('@/views/pdf/Classify.vue'),
        meta: { title: '智能分类' }
      },
      {
        path: 'stats',
        name: 'ConvertStats',
        component: () => import('@/views/pdf/Stats.vue'),
        meta: { title: '转换统计' }
      },
      {
        path: 'watch',
        name: 'FolderWatch',
        component: () => import('@/views/pdf/FolderWatch.vue'),
        meta: { title: '文件夹监控' }
      }
    ]
  },
  {
    path: '/:pathMatch(.*)*',
    redirect: '/pdf/files'
  }
]

const router = createRouter({
  history: createWebHistory(),
  routes
})

// 路由守卫
router.beforeEach((to, from, next) => {
  // 开始进度条
  NProgress.start()

  // 固定页面标题
  document.title = (to.meta.title ? `${to.meta.title} - ` : '') + 'PDFUtil 文档管理与全文检索系统'

  next()
})

router.afterEach(() => {
  // 结束进度条
  NProgress.done()
})

export default router
