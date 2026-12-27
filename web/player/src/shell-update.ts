export function shellUpdate(changed: () => void) {
  let registration: ServiceWorkerRegistration | undefined
  function waiting() {
    return registration && navigator.serviceWorker.controller ? registration.waiting : null
  }
  let phase: 'idle' | 'applying' | 'pendingReload' = 'idle'

  if (import.meta.env.PROD && 'serviceWorker' in navigator) {
    void navigator.serviceWorker.register(import.meta.env.BASE_URL + 'sw.js').then(worker => {
      registration = worker
      const watch = () => {
        worker.installing?.addEventListener('statechange', changed)
      }
      changed()
      watch()
      worker.addEventListener('updatefound', watch)
      navigator.serviceWorker.addEventListener('controllerchange', () => {
        if (phase === 'applying') phase = 'pendingReload'
        changed()
      })
    }).catch(error => console.info('应用外壳离线缓存未启用', error))
  }

  return {
    get pendingReload() { return phase === 'pendingReload' },
    get available() { return !!waiting() },
    get applying() { return phase !== 'idle' },
    check() { void registration?.update().catch(() => {}) },
    apply() {
      const worker = waiting()
      if (!worker || phase !== 'idle') return
      phase = 'applying'
      changed()
      worker.postMessage('activate-shell')
    },
  }
}
