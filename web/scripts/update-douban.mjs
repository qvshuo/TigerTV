import { writeFile } from 'node:fs/promises'
import defaults from '../../shared/product-defaults.json' with { type: 'json' }
import categories from '../../shared/douban-categories.json' with { type: 'json' }

const collections = await Promise.all(categories.map(async ({ collection: id }) => {
  const url = new URL(`https://m.douban.com/rexxar/api/v2/subject_collection/${id}/items?playable=0&start=0&count=${defaults.doubanPageSize}`)
  const response = await fetch(url, {
    headers: { Referer: `https://m.douban.com/subject_collection/${id}` },
    signal: AbortSignal.timeout(12_000),
  })
  if (!response.ok) throw new Error(`${id} HTTP ${response.status}`)
  const raw = await response.json()
  const cards = raw.subject_collection_items.slice(0, defaults.doubanPageSize).map(item => ({
    id: String(item.id),
    title: item.title,
    year: String(item.year ?? ''),
    poster: item.pic?.large ?? '',
    rating: item.rating?.value ?? 0,
  }))
  if (!cards.length) throw new Error(`${id} 没有推荐作品`)
  return [id, cards]
}))
const snapshot = { date: new Date().toISOString().slice(0, 10), categories: Object.fromEntries(collections) }
await writeFile(new URL('../player/src/douban-snapshot.json', import.meta.url), JSON.stringify(snapshot, null, 2) + '\n')
