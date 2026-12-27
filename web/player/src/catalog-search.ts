import { search } from './api.ts'
import { type Work } from '../../common/catalog.ts'
import type { SearchRoute } from './router.ts'

type SearchState = {
  visit: SearchRoute
  works: Work[]
  status: 'loading' | 'ready' | 'failed'
}

export function catalogSearch(changed: () => void) {
  let state: SearchState | undefined
  let request: AbortController | undefined

  function start(visit: SearchRoute, retry = false) {
    const sameVisit = state?.visit.id === visit.id
    if (sameVisit && !retry) return
    const previous = sameVisit ? state?.works ?? [] : []
    request?.abort()
    const controller = new AbortController()
    request = controller
    const { signal } = controller
    state = { visit, status: 'loading', works: previous }
    void search(visit.query, signal, works => {
      if (signal.aborted) return
      state = { visit, status: 'loading', works }
      changed()
    }, previous, retry).then(({ failed, total }) => {
      if (signal.aborted || !state) return
      state.status = !state.works.length && failed === total ? 'failed' : 'ready'
      changed()
    }).catch(error => {
      if (signal.aborted || !state) return
      console.info('搜索失败', error)
      state.status = state.works.length ? 'ready' : 'failed'
      changed()
    })
  }

  return {
    get state() { return state },
    start,
    leave() {
      request?.abort()
      request = undefined
      state = undefined
    },
  }
}
