import rules from '../../shared/catalog-rules.json' with { type: 'json' }
import { object } from './http.ts'

export const isCatalogSource = (name: string) => name.includes(rules.sourceMarker) && !name.includes(rules.excludedMarker)

export type RawCatalogSite = { key: string; name: string; api: string }

export function filterConfigSites(raw: unknown, subset = ''): RawCatalogSite[] {
  const sites: RawCatalogSite[] = []
  const seen = new Set<string>()
  const selected = new Set(subset.split(',').map(key => key.trim()).filter(Boolean))
  for (const [key, value] of Object.entries(object(object(raw).api_site))) {
    const { name, api, ...rest } = object(value)
    if ((selected.size && !selected.has(key)) || !/^[a-z0-9_.-]+$/i.test(key) ||
      typeof name !== 'string' || !isCatalogSource(name) || '_comment' in rest ||
      typeof api !== 'string' || !api || seen.has(api)) continue
    seen.add(api)
    sites.push({ key, name, api })
  }
  return sites
}
