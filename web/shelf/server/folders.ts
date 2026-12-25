import { stableId31 } from '../../common/text.ts'
import type { Detail, Episode, Source } from '../../common/catalog.ts'
import { episodeNumber } from '../../common/episode.ts'
import seasons from '../../../shared/seasons.json' with { type: 'json' }

const seasonTag = new RegExp(seasons.pattern, 'i')

function libraryTitle(raw: string, folder?: number): string {
  const title = raw.trim()
  const match = seasonTag.exec(title)
  const base = match ? title.slice(0, match.index).trim() || title : title
  const digits = seasons.digits
  const tag = match?.[1] ?? match?.[2]
  let number: number | undefined
  if (tag && /^\d+$/.test(tag)) number = Number(tag)
  else if (tag && /^[一二三四五六七八九]?十[一二三四五六七八九]?$/.test(tag)) {
    const [a, b] = tag.split('十')
    number = digits.indexOf(a || '一') * 10 + digits.indexOf(b || '零')
  } else if (tag?.length === 1) number = digits.indexOf(tag)
  if (number !== undefined && folder !== undefined && folder !== number) return title
  const season = folder ?? number
  if (season === undefined) return title
  return base + (season === 1 ? '' : season === 0 ? ' 特别篇' : ' 第' + season + '季')
}

type Folder = { source: Source; alias?: string; folder: string; flat: boolean; season?: number }
export type FileRow = { name: string }
export type FolderMetadata = { title: string; year: string; original: string }
const videoExt = /\.(mp4|mkv|mov|webm|m4v|avi|ts|m2ts|flv|wmv)$/i
const episodeTag = /(?:^|[ ._-])(?:S(\d+)E|(\d+)x)(\d+)(?:-?E?(\d+))?/i
const yearSuffix = /\s*\((\d{4})\)$/
const providerTag = /\s*\[(?:tmdb|imdb|tvdb)(?:id)?[=-][^\]]+\]/gi
export function isLibraryVideo(name: string): boolean {
  return videoExt.test(name)
}

export function makeLibraryEntry(
  namespace: string,
  category: 'Movies' | 'TV Shows',
  folderName: string,
  dir: string,
  season: number | undefined,
  flat: boolean,
  metadata?: FolderMetadata,
): Folder {
  const base = folderName.replace(providerTag, '').trim()
  const yearMatch = yearSuffix.exec(base)
  const rawTitle = metadata?.title || (yearMatch ? base.slice(0, yearMatch.index).trim() : base)
  const title = category === 'Movies' || season === undefined ? rawTitle : libraryTitle(rawTitle, season)
  const alias = metadata?.original
    ? (category === 'Movies' || season === undefined ? metadata.original : libraryTitle(metadata.original, season))
    : undefined
  const id = stableId31(`${namespace}\u0000${dir}`)
  const source: Source = {
    site: { name: 'TigerShelf', gateway: 'local:shelf' },
    id,
    title,
    year: metadata?.year || yearMatch?.[1] || '',
    poster: '',
    remarks: category,
  }
  return { source, folder: dir, flat, alias, season }
}

export function parseFolderDetail(entry: Folder, rows: FileRow[]): Detail {
  const movie = entry.source.remarks === 'Movies'
  const seen = new Set<number>()
  const parsed: { order: number; episode: Episode }[] = []

  for (const row of rows) {
    if (!isLibraryVideo(row.name)) continue
    const dot = row.name.lastIndexOf('.')
    const url = `${entry.folder}/${row.name}`
    if (entry.flat) {
      const label = dot >= 0 ? row.name.slice(0, dot) : row.name
      parsed.push({
        order: episodeNumber(label) ?? Number.MAX_SAFE_INTEGER,
        episode: { name: label, url },
      })
      continue
    }

    const match = movie ? null : episodeTag.exec(row.name)
    if (!movie && (!match || Number(match[1] ?? match[2]) !== entry.season)) continue
    const first = movie ? 1 : Number(match![3])
    const end = movie ? 1 : Number(match![4] ?? first)
    if (!Number.isSafeInteger(first) || !Number.isSafeInteger(end) || end < first || end - first > 500) continue
    for (let n = first; n <= end; n++) {
      const baseLabel = movie ? '正片' : `第${n}集`
      const duplicate = seen.has(n)
      seen.add(n)
      parsed.push({
        order: n,
        episode: { name: duplicate ? `${baseLabel} · ${row.name}` : baseLabel, url },
      })
    }
  }

  parsed.sort((a, b) => a.order - b.order || a.episode.name.localeCompare(b.episode.name, 'zh', { numeric: true }))
  return {
    source: entry.source,
    overview: '',
    lines: [{ id: entry.flat ? 'files' : 'library', name: 'TigerShelf', episodes: parsed.map(item => item.episode) }],
  }
}

