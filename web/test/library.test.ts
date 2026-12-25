import { expect, test } from 'bun:test'
import { fallbackEpisode } from '../player/src/playback.ts'
import { makeLibraryEntry, parseFolderDetail } from '../shelf/server/folders.ts'

const files = (...names: string[]) => names.map(name => ({ name }))

const showS1 = makeLibraryEntry('/Media', 'TV Shows', '示例 (2025) [tmdbid=1]', '/Media/TV Shows/示例 (2025) [tmdbid=1]/Season 01', 1, false)
const showS0 = makeLibraryEntry('/Media', 'TV Shows', '示例 (2025)', '/Media/TV Shows/示例 (2025)/Season 00', 0, false)
const movie = makeLibraryEntry('/Media', 'Movies', '电影 (2026)', '/Media/Movies/电影 (2026)', 1, false)

test('Emby movies, specials and multiple episodes are indexed without direct links', () => {
  expect([showS1, showS0, movie].map(entry => entry.source.title)).toEqual(['示例', '示例 特别篇', '电影'])
  const detail = parseFolderDetail(showS1, files('示例 S01E01-E02.mp4'))
  expect(detail.lines[0].episodes.map(e => e.name)).toEqual(['第1集', '第2集'])
  expect(detail.lines[0].episodes[0].url.startsWith('/Media/')).toBe(true)
})

test('fallback uses episode number and never substitutes the array index', () => {
  const lines = [{ id: 'a', name: 'a', episodes: [{ name: '02', url: 'u' }] }]
  expect(fallbackEpisode('第2集', lines)?.episode.url).toBe('u')
  expect(fallbackEpisode('第1集', lines)).toBeUndefined()
  expect(fallbackEpisode('第2集', [{ ...lines[0], episodes: [...lines[0].episodes, { name: '2', url: 'v' }] }])).toBeUndefined()
})

test('flat folders keep source labels', () => {
  const flat = makeLibraryEntry('/Media', 'TV Shows', '示例', '/Media/TV Shows/示例', undefined, true)
  const detail = parseFolderDetail(flat, files('001.mkv', '20261029 上.mkv', '沉浸版第1期.mkv', 'S01E04.mkv'))
  expect(detail.lines[0].id).toBe('files')
  expect(detail.lines[0].episodes.map(e => e.name).sort()).toEqual(['001', '20261029 上', 'S01E04', '沉浸版第1期'])
})
