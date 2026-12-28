import { el, button } from './dom.js'

export function settingsPage(...sections) {
  return el('div', 'settings-page', el('h1', { 'data-page-focus': true, tabindex: -1 }, '设置'), sections)
}

export function settingRow(label, control) {
  return el(control.tagName === 'INPUT' ? 'label' : 'div', 'setting-row', el('span', null, label), control)
}

export function addressForm(options) {
  const { id, type, placeholder, normalize, validate, save } = options
  const label = el('label', { for: id })
  const input = el('input', { id, type, placeholder, inputmode: type === 'url' ? 'url' : undefined, oninput: () => notify('') })
  const submit = el('button', 'primary')
  const reset = button('quiet', '恢复默认', () => apply(state.fallback))
  const controls = el('div', 'form-row', input, submit)
  const status = el('p', { id: id + '-status', hidden: true })
  const form = el('form', { class: 'settings-form', novalidate: true, onsubmit(event) {
    event.preventDefault()
    if (!submit.disabled) apply(normalize(input.value))
    else if (input.getAttribute('aria-invalid') === 'true') input.focus()
  } }, el('div', 'form-field', label, controls), status)
  let state, timer, error = '', notice = ''

  function notify(text, failure = '') {
    clearTimeout(timer)
    notice = text
    error = failure
    if (text) timer = setTimeout(() => notify(''), 2500)
    render()
  }

  function render() {
    const draft = normalize(input.value)
    const validation = validate?.(draft)
    const invalid = validation || error
    status.className = invalid ? 'alert' : 'muted'
    status.setAttribute('role', invalid ? 'alert' : 'status')
    const message = invalid || state.blocked || notice
    if (status.textContent !== message) status.textContent = message
    status.hidden = !status.textContent
    input.setAttribute('aria-invalid', Boolean(invalid))
    if (status.hidden) input.removeAttribute('aria-describedby')
    else input.setAttribute('aria-describedby', status.id)
    label.textContent = state.label
    input.disabled = Boolean(state.busy)
    submit.setAttribute('aria-busy', Boolean(state.busy))
    submit.textContent = state.busy ? '保存中…' : '保存'
    reset.disabled = Boolean(state.busy || state.blocked)
    submit.disabled = reset.disabled || Boolean(validation) || draft === normalize(state.value)
    if (state.fallback == null || normalize(state.value) === state.fallback) reset.remove()
    else if (!controls.contains(reset)) controls.append(reset)
  }

  async function apply(target) {
    if (state.busy || state.blocked) return
    notify('')
    try {
      const saved = await save(target)
      state.value = saved
      input.value = saved
      notify(target === state.fallback ? '已恢复默认' : '已保存')
    } catch (e) {
      notify('', e instanceof Error ? e.message : '保存失败')
    }
    if (document.activeElement === document.body && form.isConnected) input.focus()
  }

  return {
    form,
    update(next) {
      if (!state || (state.value !== next.value && input.value === state.value)) input.value = next.value
      state = next
      render()
    },
    reset() { input.value = state.value; notify('') },
    destroy() { clearTimeout(timer) },
  }
}
