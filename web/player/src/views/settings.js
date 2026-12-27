import { el, section } from '../../../ui/dom.js'
import { addressForm, settingRow, settingsPage } from '../../../ui/settings.js'
import { webUrl } from '../api.ts'

function validServer(address) {
  if (!address) return true
  if (/[?#]/.test(address)) return false
  const valid = webUrl(address)
  const parsed = valid && new URL(valid)
  return parsed && !parsed.username && !parsed.password && !parsed.search && !parsed.hash
}

export function serverForm(id, onSave) {
  const address = addressForm({
    id, type: 'url', placeholder: 'https://danmu-api.example.com',
    normalize: value => value.trim().replace(/\/+$/, ''),
    validate: value => validServer(value) ? '' : '请输入有效的弹幕服务地址',
    save(value) { onSave(value); return value },
  })
  return {
    ...address,
    update(value, hasDefault) {
      address.update({ value, fallback: hasDefault ? '' : undefined, label: hasDefault ? '自定义服务地址' : '弹幕服务地址' })
    },
  }
}

export function settingsView(settings, edit, save) {
  const server = serverForm('server', save)
  const toggles = [['autoNext', '自动连播'], ['rememberSpeed', '记忆倍速'], ['rememberVolume', '记忆音量']]
  const playback = section('playback-heading', '播放', toggles.map(([key, label]) =>
    settingRow(label,
      el('input', { type: 'checkbox', role: 'switch', checked: settings[key], onchange: e => edit(key, e.target.checked) }))))
  const root = settingsPage(playback, section('danmaku-settings-heading', '弹幕', server.form))
  return { root, update: server.update, destroy: server.destroy }
}
