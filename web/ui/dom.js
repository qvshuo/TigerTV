export function el(tag, attrs, ...children) {
  const node = document.createElement(tag)
  if (typeof attrs === 'string') node.className = attrs
  else for (const [name, value] of Object.entries(attrs ?? {})) {
    if (value == null) continue
    if (name.startsWith('on')) node.addEventListener(name.slice(2), value)
    else if (name.startsWith('aria-')) node.setAttribute(name, String(value))
    else if (value !== false) node.setAttribute(name, value === true ? '' : value)
  }
  node.append(...children.flat().filter(item => item != null && item !== false))
  return node
}

export function button(style, label, onclick, attrs) {
  return el('button', { type: 'button', class: style, onclick, ...attrs }, label)
}

export function icon(name, size = 16) {
  const paths = {
    close: 'M6 6l12 12M6 18L18 6',
    check: 'M5 12l4 4L19 6',
    down: 'M6 9l6 6 6-6',
    search: 'M18 10a8 8 0 1 1-16 0 8 8 0 0 1 16 0M16 16l6 6',
    settings: 'M10 2h4l.6 2.4 2 .9 2.3-.9 2 3.5-1.8 1.8v4.6l1.8 1.8-2 3.5-2.3-.9-2 .9L14 22h-4l-.6-2.4-2-.9-2.3.9-2-3.5 1.8-1.8V9.7L3.1 8l2-3.6 2.3.9 2-.9ZM15 12a3 3 0 1 1-6 0 3 3 0 0 1 6 0',
  }
  const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg')
  const path = document.createElementNS(svg.namespaceURI, 'path')
  svg.classList.add('ui-icon')
  svg.setAttribute('viewBox', '0 0 24 24')
  svg.setAttribute('aria-hidden', 'true')
  svg.setAttribute('width', String(size))
  svg.setAttribute('height', String(size))
  path.setAttribute('d', paths[name])
  svg.append(path)
  return svg
}

export const spinner = () => el('span', { class: 'spinner', 'aria-hidden': true })
export const loading = text => el('span', { class: 'muted inline-status', role: 'status' }, spinner(), text)
export const feedback = (text, retry) => el('div', 'feedback', el('p', { role: 'alert' }, text), button('quiet', '重试', retry))
export const backButton = () => button('quiet', '← 返回', () => history.back())
export const section = (id, title, ...children) => el('section', { class: 'detail-section', 'aria-labelledby': id },
  el('h2', { id }, title), ...children)

export function replaceContent(parent, ...children) {
  const focused = parent.contains(document.activeElement) ? document.activeElement : null
  const key = focused?.id || focused?.getAttribute('data-focus')
  parent.replaceChildren(...children.flat().filter(Boolean))
  if (key) {
    const target = parent.querySelector('#' + CSS.escape(key) + ', [data-focus="' + CSS.escape(key) + '"]')
    target?.focus({ preventScroll: true })
  }
}
