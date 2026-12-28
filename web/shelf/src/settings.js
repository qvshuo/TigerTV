import { el, section } from '../../ui/dom.js'
import { addressForm, settingsPage } from '../../ui/settings.js'
import { formatBytes } from './api.ts'

export function storageSettings(initial, commit) {
  const fallback = initial.settings.defaultMediaDir
  const address = addressForm({
    id: 'media-dir', type: 'text', placeholder: fallback,
    normalize: value => value.trim() || fallback,
    save: async mediaDir => (await commit('settings', { mediaDir })).settings.mediaDir,
  })
  const size = el('span', 'muted')
  const usage = el('progress', { 'aria-label': '磁盘已用空间' })
  const disk = el('div', 'setting-row storage-space',
    el('div', 'storage-space-meta', el('span', null, '磁盘空间'), size), usage)
  const hint = el('p', 'muted', '切换目录不会移动旧文件。媒体库只显示新目录中的视频，补存缺失会重新下载。')
  const root = settingsPage(section('storage-settings-heading', '存储', address.form, hint, disk))

  function update({ settings, saving, storage }, action) {
    address.update({ label: '媒体保存目录', value: settings.mediaDir, fallback, busy: action === 'settings',
      blocked: saving ? '正在保存剧集，完成后可更改目录' : action && action !== 'settings' ? '请等待当前操作完成' : '' })
    usage.hidden = storage.totalBytes <= 0
    if (usage.hidden) {
      size.textContent = '暂不可用'
      return
    }
    size.textContent = '可用 ' + formatBytes(storage.availableBytes) + ' / 共 ' + formatBytes(storage.totalBytes)
    usage.max = storage.totalBytes
    usage.value = storage.totalBytes - storage.availableBytes
  }

  return { root, update, destroy: address.destroy }
}
