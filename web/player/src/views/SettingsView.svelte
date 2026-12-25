<script lang="ts">
  import type { Settings } from '../storage.ts'
  import DanmakuServerForm from './DanmakuServerForm.svelte'

  const playbackSettings = [
    ['autoNext', '自动连播'], ['rememberSpeed', '记忆倍速'],
    ['rememberVolume', '记忆音量'],
  ] as const

  type PlaybackSettingKey = typeof playbackSettings[number][0]

  let {
    settings,
    defaultDanmaku,
    onToggleSetting,
    onSaveServer,
  }: {
    settings: Settings
    defaultDanmaku: boolean
    onToggleSetting: (key: PlaybackSettingKey, value: boolean) => void
    onSaveServer: (address: string) => void
  } = $props()
</script>

<div class="settings-page">
  <h1 data-page-focus tabindex="-1">设置</h1>
  <section class="detail-section" aria-labelledby="playback-heading">
    <h2 id="playback-heading" class="catalog-lead">播放</h2>
    {#each playbackSettings as [key, label] (key)}
      <label class="setting-row">
        <span>{label}</span>
        <input type="checkbox" role="switch" checked={settings[key]} onchange={event => onToggleSetting(key, event.currentTarget.checked)} />
      </label>
    {/each}
  </section>
  <section class="detail-section" aria-labelledby="danmaku-settings-heading">
    <h2 id="danmaku-settings-heading">弹幕</h2>
    <DanmakuServerForm
      inPlayer={false}
      {defaultDanmaku}
      savedServer={settings.danmakuServer}
      onSave={onSaveServer}
    />
  </section>
</div>
