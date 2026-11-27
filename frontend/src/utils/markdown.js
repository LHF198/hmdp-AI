/**
 * 轻量级安全 Markdown 渲染器（零外部依赖）：
 * 先对输入进行完整 HTML 转义，再转换 **加粗**、`行内代码`、无序/有序列表与换行，
 * 避免流式输出拼接任意 HTML 带来的 XSS 风险。
 */

function escapeHtml(raw) {
  return String(raw || '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;')
}

function formatInline(escapedLine) {
  return escapedLine
    .replace(/`([^`\n]+)`/g, '<code class="ai-md-inline-code">$1</code>')
    .replace(/\*\*([^*\n]+)\*\*/g, '<strong>$1</strong>')
}

export function renderSimpleMarkdown(text) {
  if (!text) return ''
  const escaped = escapeHtml(text)
  const lines = escaped.split(/\r?\n/)
  const out = []
  let inUl = false
  let inOl = false

  const closeLists = () => {
    if (inUl) {
      out.push('</ul>')
      inUl = false
    }
    if (inOl) {
      out.push('</ol>')
      inOl = false
    }
  }

  for (const line of lines) {
    const ulMatch = line.match(/^\s*[-*]\s+(.*)$/)
    const olMatch = line.match(/^\s*\d+\.\s+(.*)$/)

    if (ulMatch) {
      if (inOl) {
        out.push('</ol>')
        inOl = false
      }
      if (!inUl) {
        out.push('<ul class="ai-md-list">')
        inUl = true
      }
      out.push(`<li>${formatInline(ulMatch[1])}</li>`)
    } else if (olMatch) {
      if (inUl) {
        out.push('</ul>')
        inUl = false
      }
      if (!inOl) {
        out.push('<ol class="ai-md-list">')
        inOl = true
      }
      out.push(`<li>${formatInline(olMatch[1])}</li>`)
    } else {
      closeLists()
      if (line.trim() === '') {
        out.push('<div class="ai-md-gap"></div>')
      } else {
        out.push(`<p class="ai-md-p">${formatInline(line)}</p>`)
      }
    }
  }
  closeLists()
  return out.join('')
}
