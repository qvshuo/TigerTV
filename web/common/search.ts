import networkTimeouts from '../../shared/network-timeouts.json' with { type: 'json' }
import productDefaults from '../../shared/product-defaults.json' with { type: 'json' }
import { sourceFrom, vodPage, workId, type Site, type Source, type Work } from './catalog.ts'

type GatewaySite = Site & { gateway: string }

export type SearchIndex = {
  works: Map<string, Work>
  order: Map<string, number>
  completed: Set<string>
  seen: Map<string, Set<number>>
}

export async function searchSites<T extends GatewaySite>(
  config: T[],
  signal: AbortSignal,
  getPage: (site: T, page: number, signal: AbortSignal) => Promise<unknown>,
  normalizePoster: (value: string) => string,
  changed?: (index: SearchIndex) => void,
) {
  const order = new Map(config.map((site, index) => [site.gateway, index]))
  const completed = new Set<string>()
  const works = new Map<string, Work>()
  const seen = new Map<string, Set<number>>()
  const index = { works, order, completed, seen }
  let sourceCount = 0
  async function searchSite(site: T, siteIndex: number) {
    const budget = AbortSignal.any([signal, AbortSignal.timeout(networkTimeouts.searchSiteMs)])
    const resourceIds = new Set<number>()
    seen.set(site.gateway, resourceIds)
    let complete = true
    try {
      for (let page = 1; page <= productDefaults.searchMaxPages; page++) {
        const { rows, pages } = vodPage(await getPage(site, page, budget))
        budget.throwIfAborted()
        const inserts = new Map<string, { sources: Source[]; index: number }>()
        for (const row of rows) {
          let source: Source
          try { source = sourceFrom(site, row, normalizePoster) } catch {
            complete = false
            continue
          }
          if (resourceIds.has(source.id)) continue
          resourceIds.add(source.id)
          sourceCount++
          const id = workId(source)
          let insert = inserts.get(id)
          if (!insert) {
            const group = works.get(id)
            const sources = group ? [...group.sources] : []
            const next = sources.findIndex(item => order.get(item.site.gateway!)! > siteIndex)
            insert = { sources, index: next < 0 ? sources.length : next }
            inserts.set(id, insert)
            works.set(id, { id, display: group?.display ?? source, sources })
          }
          insert.sources.splice(insert.index++, 0, source)
        }
        if (inserts.size) changed?.(index)
        if (!rows.length || page >= pages) break
        if (page === productDefaults.searchMaxPages) throw new Error(`搜索分页超过 ${productDefaults.searchMaxPages} 页`)
      }
      if (complete) completed.add(site.gateway)
    } catch { signal.throwIfAborted() }
  }
  let next = 0
  await Promise.all(Array.from({ length: Math.min(networkTimeouts.searchConcurrency, config.length) }, async () => {
    while (!signal.aborted && next < config.length) {
      const index = next++
      await searchSite(config[index], index)
    }
  }))
  signal.throwIfAborted()
  const failures = config.length - completed.size
  return { index, failures, sourceCount }
}
