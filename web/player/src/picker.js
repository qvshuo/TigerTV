import { button, el, icon } from '../../ui/dom.js'

export function choicePicker(id, label, onSelect) {
  let items = []
  const text = el('span')
  const trigger = button('picker-trigger', [text, icon('down', 18)], null, {
    id, popovertarget: id + '-list', 'aria-haspopup': 'listbox', 'aria-controls': id + '-list', 'aria-expanded': false,
    onkeydown(event) {
      if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
        event.preventDefault()
        list.showPopover()
      }
    },
  })
  const list = el('div', { id: id + '-list', role: 'listbox', 'aria-label': label, popover: 'auto', tabindex: -1,
    onkeydown: navigate, onbeforetoggle(event) {
      const open = event.newState === 'open'
      trigger.setAttribute('aria-expanded', open)
      const parent = trigger.closest('dialog')
      if (open) {
        position()
        parent.addEventListener('scroll', position)
        window.addEventListener('resize', position)
      } else {
        parent?.removeEventListener('scroll', position)
        window.removeEventListener('resize', position)
      }
    },
    ontoggle(event) {
      if (event.newState === 'open') focusItem(Math.max(0, items.findIndex(item => item.id === selected)))
    },
  })
  const root = el('div', 'picker-field', el('label', { for: id }, label), trigger, list)
  let selected

  function position() {
    const rect = trigger.getBoundingClientRect()
    const above = rect.top
    const below = window.innerHeight - rect.bottom
    const up = below < 240 && above > below
    list.style.width = rect.width + 'px'
    list.style.left = rect.left + 'px'
    list.style.top = up ? 'auto' : rect.bottom + 4 + 'px'
    list.style.bottom = up ? window.innerHeight - rect.top + 4 + 'px' : 'auto'
    list.style.maxHeight = Math.min(320, (up ? above : below) - 16) + 'px'
  }

  function focusItem(index) {
    const item = list.children[index]
    item?.focus({ preventScroll: true })
    item?.scrollIntoView({ block: 'nearest' })
  }

  function navigate(event) {
    const index = Array.from(list.children).indexOf(event.target)
    const last = items.length - 1
    switch (event.key) {
      case 'ArrowDown': focusItem(Math.min(index + 1, last)); break
      case 'ArrowUp': focusItem(Math.max(index - 1, 0)); break
      case 'Home': focusItem(0); break
      case 'End': focusItem(last); break
      case 'Escape': event.preventDefault(); list.hidePopover(); trigger.focus(); return
      case 'Tab': list.hidePopover(); trigger.focus(); return
      default: return
    }
    event.preventDefault()
  }

  function update(options, value) {
    items = options
    selected = value
    text.textContent = items.find(item => item.id === value)?.label || '请选择'
    trigger.disabled = !items.length
    const focused = list.contains(document.activeElement) && document.activeElement?.getAttribute('data-id')
    list.replaceChildren(...items.map(item => button('', [item.label, item.id === value && icon('check')], () => {
      list.hidePopover()
      trigger.focus()
      onSelect(item.id)
    }, { 'data-id': item.id, role: 'option', 'aria-selected': item.id === value, tabindex: -1 })))
    if (focused) focusItem(Math.max(0, items.findIndex(item => String(item.id) === focused)))
    if (!items.length) {
      list.hidePopover()
      root.remove()
    }
  }

  return { root, update, close: () => list.hidePopover() }
}
