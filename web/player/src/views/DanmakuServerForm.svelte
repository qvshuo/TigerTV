<script lang="ts">
  import { webUrl } from '../api.ts'

  let {
    inPlayer = false,
    defaultDanmaku,
    savedServer,
    onSave,
  }: {
    inPlayer?: boolean
    defaultDanmaku: boolean
    savedServer: string
    onSave: (address: string) => void
  } = $props()

  let server = $state('')
  let savedAt = $state(0)
  let savedNotice = $state('')
  let draft = $state<HTMLInputElement>()

  function isValidServer(address: string) {
    if (!address) return true
    if (/[?#]/.test(address)) return false
    const valid = webUrl(address)
    const parsed = valid ? new URL(valid) : undefined
    return Boolean(parsed && !parsed.username && !parsed.password && !parsed.search && !parsed.hash)
  }

  $effect(() => { server = savedServer })
  $effect(() => {
    if (!savedAt) return
    const timeout = window.setTimeout(() => { savedAt = 0 }, 2500)
    return () => { window.clearTimeout(timeout) }
  })

  const normalizedSaved = $derived(savedServer.trim().replace(/\/+$/, ''))
  const draftServer = $derived(server.trim().replace(/\/+$/, ''))
  const serverValid = $derived(isValidServer(draftServer))
  const serverError = $derived(!serverValid ? '请输入有效的弹幕服务地址' : '')
  const canSave = $derived(serverValid && draftServer !== normalizedSaved)
  const statusText = $derived(serverError || (savedAt ? savedNotice : ''))

  export function reset() {
    server = savedServer
    savedAt = 0
    savedNotice = ''
  }

  function apply(address: string) {
    onSave(address)
    server = address
    savedNotice = !address && defaultDanmaku ? '已恢复默认' : '已保存'
    savedAt = Date.now()
  }

  function submit(event: SubmitEvent) {
    event.preventDefault()
    if (!canSave) {
      if (!serverValid) draft?.focus()
      return
    }
    apply(draftServer)
  }
</script>

<form class="settings-form" onsubmit={submit} novalidate>
  <div class="form-field">
    <label for={inPlayer ? 'player-server' : 'server'}>{defaultDanmaku ? '自定义服务地址' : '弹幕服务地址'}</label>
    <div class="search-form">
      <input
        id={inPlayer ? 'player-server' : 'server'}
        type="url"
        inputmode="url"
        bind:this={draft}
        bind:value={server}
        placeholder="https://danmu-api.example.com"
        aria-invalid={!!serverError}
        aria-describedby={statusText ? (inPlayer ? 'player-server-status' : 'server-status') : undefined}
        oninput={() => { savedAt = 0 }}
      />
      <button class="primary" disabled={!canSave}>保存</button>
      {#if defaultDanmaku && normalizedSaved}
        <button type="button" class="quiet" onclick={() => { apply(''); draft?.focus() }}>恢复默认</button>
      {/if}
    </div>
  </div>
  <p class={serverError ? 'alert' : 'muted'} role={serverError ? 'alert' : 'status'} id={inPlayer ? 'player-server-status' : 'server-status'} hidden={!statusText}>{statusText}</p>
</form>
