import { onMount } from 'svelte'

export function shellUpdate(canReload: () => boolean) {
  let registration = $state.raw<ServiceWorkerRegistration>()
  let waiting = $state<ServiceWorker | null>(null)
  let applying = $state(false)
  let reloadPending = $state(false)

  $effect(() => {
    if (reloadPending && canReload()) location.reload()
  })

  onMount(() => {
    if (!import.meta.env.PROD || !('serviceWorker' in navigator)) return
    const scope = new AbortController()
    void navigator.serviceWorker.register(import.meta.env.BASE_URL + 'sw.js').then(worker => {
      if (scope.signal.aborted) return
      registration = worker
      const update = () => { waiting = navigator.serviceWorker.controller ? worker.waiting : null }
      const watch = () => {
        worker.installing?.addEventListener('statechange', update, { signal: scope.signal })
      }
      update()
      watch()
      worker.addEventListener('updatefound', watch, { signal: scope.signal })
      navigator.serviceWorker.addEventListener('controllerchange', () => {
        update()
        if (applying) reloadPending = true
      }, { signal: scope.signal })
    }).catch(error => console.info('应用外壳离线缓存未启用', error))
    return () => scope.abort()
  })

  return {
    get available() { return waiting !== null },
    get applying() { return applying },
    check() { void registration?.update().catch(() => {}) },
    apply() {
      if (!waiting || applying) return
      applying = true
      waiting.postMessage('activate-shell')
    },
  }
}
