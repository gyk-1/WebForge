/**
 * 可视化编辑器：对同源预览 iframe 里的元素进行 hover 高亮、点击选中，
 * 并采集选中元素信息（选择器 + outerHTML 片段）供拼接进 AI 消息。
 *
 * 实现取同源之便：父页直接在 iframe.contentDocument 上挂监听器，
 * 不走"注入脚本 + postMessage"（那是跨域受限时的方案）。
 */

export interface SelectedElementInfo {
  tagName: string
  id: string
  className: string
  selector: string
  textContent: string
  outerHTML: string
  pagePath: string
}

const HOVER_CLASS = 'wf-edit-hover'
const SELECTED_CLASS = 'wf-edit-selected'
const STYLE_ID = 'wf-visual-editor-style'
const TEXT_LIMIT = 100
const OUTER_HTML_LIMIT = 300

const EDITOR_CSS = `
.${HOVER_CLASS}{outline:1px dashed #1890ff !important;outline-offset:-1px;}
.${SELECTED_CLASS}{outline:2px solid #1890ff !important;outline-offset:-2px;}
`

/** Vue 预览渲染产物带 scoped 属性，源码里没有，剔除后再给模型当定位锚点 */
function stripScopedAttrs(html: string): string {
  return html.replace(/\s+data-v-[0-9a-f]+(?:="[^"]*")?/g, '')
}

function buildSelector(el: Element): string {
  const parts: string[] = []
  let node: Element | null = el
  while (node && node.nodeType === Node.ELEMENT_NODE) {
    let part = node.tagName.toLowerCase()
    if (node.id) {
      parts.unshift(`${part}#${node.id}`)
      break
    }
    const parent: Element | null = node.parentElement
    if (parent) {
      const siblings = Array.from(parent.children).filter(
        (c) => c.tagName === node!.tagName
      )
      if (siblings.length > 1) {
        part += `:nth-child(${Array.from(parent.children).indexOf(node) + 1})`
      }
    }
    parts.unshift(part)
    node = parent
  }
  return parts.join(' > ')
}

function collectInfo(el: Element): SelectedElementInfo {
  // 高亮类名只加在选中元素自身，克隆一份去掉，避免污染发给模型的源码锚点
  const clone = el.cloneNode(true) as Element;
  clone.classList.remove(HOVER_CLASS, SELECTED_CLASS);
  const outer = stripScopedAttrs(clone.outerHTML);
  return {
    tagName: el.tagName.toLowerCase(),
    id: el.id || '',
    className: typeof el.className === 'string' ? el.className : '',
    selector: buildSelector(el),
    textContent: (el.textContent || '').trim().slice(0, TEXT_LIMIT),
    outerHTML: outer.slice(0, OUTER_HTML_LIMIT),
    pagePath: (() => {
      try {
        return el.ownerDocument.defaultView?.location.pathname || '/'
      } catch {
        return '/'
      }
    })(),
  }
}

export function formatSelectedElement(info: SelectedElementInfo): string {
  return [
    '',
    '',
    '选中元素信息：',
    `- 页面路径: ${info.pagePath}`,
    `- 标签: ${info.tagName}${info.id ? `, id: ${info.id}` : ''}, 选择器: ${info.selector}`,
    `- 文本内容: ${info.textContent}`,
    '- HTML 片段:',
    info.outerHTML,
  ].join('\n')
}

export class VisualEditor {
  enabled = false
  selectedInfo: SelectedElementInfo | null = null
  onSelectionChange?: (info: SelectedElementInfo | null) => void

  private doc: Document | null = null
  private hoverEl: Element | null = null
  private selectedEl: Element | null = null

  /** iframe 每次 load 后调用；换文档后旧监听器随旧文档一起销毁，直接重挂 */
  attach(iframe: HTMLIFrameElement) {
    this.detach()
    let doc: Document
    try {
      doc = iframe.contentDocument!
    } catch {
      // 跨域时静默降级：编辑模式不可用，其余功能不受影响
      return
    }
    if (!doc || !doc.head) return
    this.doc = doc
    const style = doc.createElement('style')
    style.id = STYLE_ID
    style.textContent = EDITOR_CSS
    doc.head.appendChild(style)

    doc.addEventListener('mouseover', this.handleMouseOver)
    doc.addEventListener('click', this.handleClick, true)
  }

  detach() {
    if (!this.doc) return
    this.doc.removeEventListener('mouseover', this.handleMouseOver)
    this.doc.removeEventListener('click', this.handleClick, true)
    this.doc = null
    this.hoverEl = null
    this.selectedEl = null
  }

  setEnabled(on: boolean) {
    this.enabled = on
    if (!on) {
      this.clearHighlight(this.hoverEl)
      this.clearSelection()
    }
  }

  clearSelection() {
    this.clearHighlight(this.selectedEl)
    this.selectedEl = null
    this.selectedInfo = null
    this.onSelectionChange?.(null)
  }

  private clearHighlight(el: Element | null) {
    if (!el) return
    el.classList.remove(HOVER_CLASS, SELECTED_CLASS)
  }

  private handleMouseOver = (e: MouseEvent) => {
    if (!this.enabled) return
    const target = e.target as Element
    if (target === this.hoverEl || target === this.selectedEl) return
    this.clearHighlight(this.hoverEl)
    this.hoverEl = target
    if (target !== this.selectedEl) target.classList.add(HOVER_CLASS)
  }

  private handleClick = (e: MouseEvent) => {
    if (!this.enabled) return
    // 编辑模式下拦截页面自身的点击（跳转、按钮行为）
    e.preventDefault()
    e.stopPropagation()
    const target = e.target as Element
    this.clearHighlight(this.selectedEl)
    this.selectedEl = target
    this.clearHighlight(this.hoverEl)
    target.classList.add(SELECTED_CLASS)
    this.selectedInfo = collectInfo(target)
    this.onSelectionChange?.(this.selectedInfo)
  }
}
