import { onMount } from 'svelte'

export function shellUpdate() {
  let waiting = $state<ServiceWorker | null>(null)
  let applying = $state(false)

  onMount(() => {
    if (!import.meta.env.PROD || !('serviceWorker' in navigator)) return
    const scope = new AbortController()
    void navigator.serviceWorker.register(import.meta.env.BASE_URL + 'sw.js').then(registration => {
      if (scope.signal.aborted) return
      const update = () => { waiting = navigator.serviceWorker.controller ? registration.waiting : null }
      const watch = () => {
        registration.installing?.addEventListener('statechange', update, { signal: scope.signal })
      }
      update()
      watch()
      registration.addEventListener('updatefound', watch, { signal: scope.signal })
      navigator.serviceWorker.addEventListener('controllerchange', () => {
        update()
        if (applying) location.reload()
      }, { signal: scope.signal })
    }).catch(error => console.info('应用外壳离线缓存未启用', error))
    return () => scope.abort()
  })

  return {
    get available() { return waiting !== null },
    get applying() { return applying },
    apply() {
      if (!waiting || applying) return
      applying = true
      waiting.postMessage('activate-shell')
    },
  }
}
