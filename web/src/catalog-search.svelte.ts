import { search, type Work } from './api.ts'
import type { SearchRoute } from './router.svelte.ts'

type SearchState = {
  visit: SearchRoute
  works: Work[]
  status: 'loading' | 'ready' | 'partial' | 'failed'
}

export function catalogSearch() {
  let state = $state.raw<SearchState>()
  let request: AbortController | undefined

  function start(visit: SearchRoute, retry = false) {
    const sameVisit = state?.visit.id === visit.id
    if (sameVisit && !retry) return
    const previous = sameVisit ? state?.works ?? [] : []
    request?.abort()
    const controller = new AbortController()
    request = controller
    const { signal } = controller
    let received = previous
    state = { visit, status: 'loading', works: received }
    void search(visit.query, signal, works => {
      received = works
      state = { visit, status: 'loading', works }
    }, previous).then(({ failed, total }) => {
      if (signal.aborted) return
      const status = !failed ? 'ready' : received.length || failed < total ? 'partial' : 'failed'
      state = { visit, status, works: received }
    }).catch(error => {
      if (signal.aborted) return
      console.info('搜索失败', error)
      state = { visit, status: received.length ? 'partial' : 'failed', works: received }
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
