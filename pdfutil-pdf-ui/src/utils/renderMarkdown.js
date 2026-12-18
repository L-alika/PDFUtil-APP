import { marked } from 'marked'
import DOMPurify from 'dompurify'

/**
 * 渲染 Markdown 为可安全插入 v-html 的 HTML。
 * 文档内容来自用户上传文件，属于不可信输入，marked 输出必须经
 * DOMPurify 消毒，防止存储型 XSS（如 <img onerror>、javascript: 链接）。
 */
export function renderMarkdown(md) {
  if (!md) return ''
  const html = marked.parse(md)
  // marked 在未启用异步扩展时返回 string；防御性处理 Promise 情况
  if (typeof html !== 'string') return ''
  return DOMPurify.sanitize(html)
}
