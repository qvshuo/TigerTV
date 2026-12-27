import { categories, hot, recommendations as loadRecommendations, type HotItem } from './api.ts'

export function homeRecommendations(changed: () => void) {
  let recommendations: { category: string; kind: 'loading' | 'ready' | 'failed'; items: HotItem[] } | undefined
  let visible = 20
  let request: AbortController | undefined

  function load(id: string) {
    request?.abort()
    const visit = new AbortController()
    request = visit
    const previous = recommendations
    if (previous?.category !== id) visible = 20
    const current = previous?.category === id ? previous.items : []
    recommendations = { category: id, kind: 'loading', items: current }
    const loading = loadRecommendations(id, visit.signal)
    const fallback = loading.fallback.catch(() => [])
    void fallback.then(items => {
      if (!visit.signal.aborted && recommendations?.kind === 'loading' && !recommendations.items.length) {
        recommendations = { category: id, kind: 'loading', items }
        changed()
      }
    })
    void loading.current.then(async items => {
      if (visit.signal.aborted) return
      recommendations = { category: id, kind: 'ready', items }
      changed()
      for (const [other] of categories) {
        if (visit.signal.aborted) break
        if (other !== id) await hot(other, visit.signal, 'low').catch(() => {})
      }
    }).catch(async error => {
      const cached = await fallback
      if (!visit.signal.aborted) {
        recommendations = { category: id, kind: 'failed', items: recommendations?.items.length ? recommendations.items : cached }
        changed()
        console.info('豆瓣推荐读取失败', id, error)
      }
    })
  }

  return {
    get category() { return recommendations?.category ?? categories[0][0] },
    get items() { return recommendations?.items ?? [] },
    get kind() { return recommendations?.kind ?? 'loading' },
    get visible() { return visible },
    set visible(value: number) { visible = value },
    load,
    leave() { request?.abort() },
  }
}
