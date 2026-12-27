import heuristics from '../../shared/hls-heuristics.json' with { type: 'json' }

export type Interval = { start: number; end: number }
type ByteRange = { length: number; offset: number }
type InitMap = { tag: string; key: string }
export type HlsSegment = {
  uri: string
  duration: string
  micros: number
  discontinuity: boolean
  key: string
  implicitIv: boolean
  tags: string[]
  map?: InitMap
  byteRange?: ByteRange
}
export type HlsVod = {
  headers: string[]
  segments: HlsSegment[]
  sequence: number
  trailingDiscontinuity: boolean
}

export const trimPlaylistStart = (raw: string) => raw.replace(/^[\uFEFF \t\r\n]+/, '')

export function isAdDuration(seconds: number): boolean {
  return seconds >= heuristics.common.minSeconds && seconds <= heuristics.common.maxSeconds
}

function parseRange(raw: string, previousEnd?: number): ByteRange | undefined {
  const parts = /^([0-9]+)(?:@([0-9]+))?$/.exec(raw)
  if (!parts) return
  const length = Number(parts[1])
  const offset = parts[2] === undefined ? previousEnd : Number(parts[2])
  if (offset === undefined || length <= 0 || !Number.isSafeInteger(length + offset)) return
  return { length, offset }
}

export function parseHlsAttributes(text: string) {
  const items = [...text.matchAll(/([A-Z-]+)=("[^"]*"|[^,]+)/g)]
  const values = new Map(items.map(([, name, value]) => [name, value]))
  if (values.size === items.length && items.map(item => item[0]).join(',') === text) return values
}

export function parseHlsVod(text: string): HlsVod | undefined {
  const lines = trimPlaylistStart(text).split(/\r?\n/).filter(Boolean)
  if (lines[0] !== '#EXTM3U' || lines.at(-1) !== '#EXT-X-ENDLIST') return
  const end = lines.indexOf('#EXT-X-ENDLIST')
  if (end !== lines.length - 1 && (end < 4 || lines.length !== end + 6 ||
    !/^[0-9a-f]+$/.test(lines[end + 1]) || lines[end - 3] !== '#EXT-X-DISCONTINUITY' ||
    lines.slice(end - 3, end).some((line, index) => line !== lines[end + 2 + index]))) return
  const headers = ['#EXTM3U']
  const segments: HlsSegment[] = []
  let duration = ''
  let micros = 0
  let total = 0
  let key = ''
  let implicitIv = false
  let map: InitMap | undefined
  let range: string | undefined
  let tags: string[] = []
  let discontinuity = false
  for (const line of lines.slice(1, end)) {
    if (line.startsWith('#EXTINF:')) {
      if (duration || !line.includes(',')) return
      const seconds = Number(line.slice(8, line.indexOf(',')))
      micros = Math.round(seconds * 1e6)
      total += micros
      if (!Number.isSafeInteger(total) || micros <= 0 || seconds > 86400 || Math.abs(seconds * 1e6 - micros) > 1e-6) return
      duration = line
    } else if (line === '#EXT-X-DISCONTINUITY') {
      if (duration || discontinuity) return
      discontinuity = true
    } else if (line.startsWith('#EXT-X-KEY:')) {
      const attrs = parseKey(line.slice(11))
      if (duration || !attrs) return
      key = line
      implicitIv = attrs.get('METHOD') === 'AES-128' && !attrs.has('IV')
    } else if (line.startsWith('#EXT-X-MAP:')) {
      const attrs = parseHlsAttributes(line.slice(11))
      if (duration || implicitIv || !attrs || [...attrs.keys()].some(name => name !== 'URI' && name !== 'BYTERANGE') ||
          !/^"[^"\s]+"$/.test(attrs.get('URI') ?? '')) return
      const mapRange = attrs.get('BYTERANGE')
      if (mapRange !== undefined && (!/^"[^"]+"$/.test(mapRange) || !parseRange(mapRange.slice(1, -1)))) return
      map = { tag: line, key }
    } else if (line.startsWith('#EXT-X-BYTERANGE:')) {
      if (range !== undefined) return
      range = line.slice(17)
    } else if (line.startsWith('#EXT-X-PROGRAM-DATE-TIME:') || line.startsWith('#EXT-X-CUE-OUT:') || line === '#EXT-X-CUE-IN') {
      if (duration) return
      tags.push(line)
    } else if (line.startsWith('#') && !line.startsWith('#EXT')) {
      continue
    } else if (line.startsWith('#')) {
      if (duration || segments.length || !/^#EXT-X-(?:VERSION:\d+|TARGETDURATION:\d+|MEDIA-SEQUENCE:\d+|PLAYLIST-TYPE:VOD)$/.test(line)) return
      headers.push(line)
    } else {
      if (!duration || line.trim() !== line || /\s/.test(line)) return
      const previous = segments.at(-1)
      const prior = previous?.uri === line ? previous.byteRange : undefined
      const byteRange = range === undefined ? undefined : parseRange(range, prior && prior.offset + prior.length)
      if (range !== undefined && !byteRange) return
      segments.push({ uri: line, duration, micros, discontinuity, key, implicitIv, tags, map, byteRange })
      range = undefined
      tags = []
      discontinuity = false
      duration = ''
    }
  }
  if (duration || range !== undefined || tags.length || !segments.length) return
  const sequences = headers.filter(line => line.startsWith('#EXT-X-MEDIA-SEQUENCE:'))
  if (sequences.length > 1) return
  const sequence = sequences[0] ? Number(sequences[0].slice('#EXT-X-MEDIA-SEQUENCE:'.length)) : 0
  if (!Number.isSafeInteger(sequence) || !Number.isSafeInteger(sequence + segments.length)) return
  return { headers, segments, sequence, trailingDiscontinuity: discontinuity }
}

function parseKey(text: string) {
  const values = parseHlsAttributes(text)
  if (!values) return
  if (text === 'METHOD=NONE') return values
  const iv = values.get('IV')
  const format = values.get('KEYFORMAT')
  if (values.get('METHOD') !== 'AES-128' || !/^"[^"]+"$/.test(values.get('URI') ?? '') ||
    (iv !== undefined && !/^0x[\da-f]{32}$/i.test(iv)) || (format !== undefined && format !== '"identity"') ||
    [...values.keys()].some(key => !['METHOD', 'URI', 'IV', 'KEYFORMAT'].includes(key))) return
  return values
}

export const isEncryptedSegment = (segment: HlsSegment) => Boolean(segment.key && segment.key !== '#EXT-X-KEY:METHOD=NONE')
const uriPath = (uri: string) => uri.split(/[?#]/, 1)[0].replace(/^(?:[A-Za-z][A-Za-z0-9+.-]*:)?\/\/[^/]*/, '')

function segmentPath(uri: string, baseDirectory: string) {
  const path = uriPath(uri)
  const absolute = path.startsWith('/') ? path : baseDirectory + path
  const parts: string[] = []
  for (const part of absolute.slice(1).split('/')) {
    const lower = part.toLowerCase()
    if (lower === '..' || lower === '%2e%2e' || lower === '%2e.' || lower === '.%2e') parts.pop()
    else if (lower !== '.' && lower !== '%2e') parts.push(part)
  }
  return '/' + parts.join('/')
}

const strategies = heuristics.strategies.map(strategy => ({
  ...strategy,
  segmentPattern: new RegExp(`^(?:${strategy.segmentPath})$`),
  contentPattern: strategy.contentPath ? new RegExp(`^(?:${strategy.contentPath})$`) : undefined,
}))

function smartAdIndices(segments: HlsSegment[], playlistUrl: string) {
  const accepted = new Set<number>()
  function propose(start: number, end: number) {
    let micros = 0
    for (let index = start; index < end; index++) {
      if (accepted.has(index)) return
      micros += segments[index].micros
    }
    if (!isAdDuration(micros / 1e6)) return
    for (let index = start; index < end; index++) accepted.add(index)
  }

  const path = uriPath(playlistUrl)
  const baseDirectory = path.slice(0, path.lastIndexOf('/') + 1) || '/'
  const spliceBoundaries = [0]
  for (let index = 1; index < segments.length; index++) if (segments[index].discontinuity) spliceBoundaries.push(index)
  if (spliceBoundaries.length === 1) return accepted
  spliceBoundaries.push(segments.length)
  const paths: string[] = []
  const pathAt = (index: number) => paths[index] ??= segmentPath(segments[index].uri, baseDirectory)
  for (const strategy of strategies) {
    const { segmentPattern, contentPattern } = strategy
    const contentSide = (uri: string) => contentPattern ? contentPattern.test(uri) : !segmentPattern.test(uri)
    const seenDurations = new Set<number>()
    const innerOffsets = strategy.innerDiscontinuityOffsets
    const boundaryStep = innerOffsets?.length ? 2 : 1
    const grouped = strategy.repeated ? new Map<string, [number, number][]>() : undefined
    const runs: [number, number][] = []
    for (let index = strategy.repeated ? 0 : 1; index + boundaryStep < spliceBoundaries.length; index++) {
      const start = spliceBoundaries[index]
      const end = spliceBoundaries[index + boundaryStep]
      if (innerOffsets?.length && !innerOffsets.includes(spliceBoundaries[index + 1] - start)) continue
      if (end === segments.length && !strategy.allowEnd) continue
      const count = end - start
      const durationIndex = strategy.durationsMicros?.findIndex(durations => durations.length === count &&
        durations.every((micros, offset) => segments[start + offset].micros === micros)) ?? -1
      const windows = strategy.durationWindowsMicros
      if (durationIndex < 0 && !(windows?.length === count && windows.every(([min, max], offset) =>
        segments[start + offset].micros >= min && segments[start + offset].micros <= max))) continue
      if (start > 0 && !contentSide(pathAt(start - 1))) continue
      if (end < segments.length && !contentSide(pathAt(end))) continue
      let candidate = start
      while (candidate < end && !isEncryptedSegment(segments[candidate]) && segmentPattern.test(pathAt(candidate))) candidate++
      if (candidate < end) continue
      if (durationIndex >= 0) seenDurations.add(durationIndex)
      if (grouped) {
        const key = JSON.stringify(segments.slice(start, end).map((segment, offset) => [pathAt(start + offset), segment.byteRange]))
        const matching = grouped.get(key)
        if (matching) matching.push([start, end])
        else grouped.set(key, [[start, end]])
      } else runs.push([start, end])
    }
    if (strategy.requireAllDurations && seenDurations.size !== strategy.durationsMicros?.length) continue
    for (const matching of grouped?.values() ?? [runs]) if (!strategy.repeated || matching.length > 1) {
      for (const [start, end] of matching) propose(start, end)
    }
  }

  return accepted
}

export function filterPlaylist(text: string, playlistUrl = ''): { text: string; removed: Interval[] } | undefined {
  if (!text.includes('#EXT-X-DISCONTINUITY')) return
  const playlist = parseHlsVod(text)
  if (!playlist) return
  const filtered = filterVod(playlist, playlistUrl)
  if (!filtered) return
  const { headers, segments, removed } = filtered
  const output = [...headers]
  let outputKey = ''
  let outputMap: InitMap | undefined
  function emitKey(key: string) {
    if (key === outputKey) return
    output.push(key || '#EXT-X-KEY:METHOD=NONE')
    outputKey = key
  }
  for (const segment of segments) {
    if (segment.discontinuity) output.push('#EXT-X-DISCONTINUITY')
    const { map, byteRange } = segment
    if (map && (map.tag !== outputMap?.tag || map.key !== outputMap?.key)) {
      emitKey(map.key)
      output.push(map.tag)
      outputMap = map
    }
    emitKey(segment.key)
    output.push(...segment.tags, segment.duration)
    if (byteRange) output.push(`#EXT-X-BYTERANGE:${byteRange.length}@${byteRange.offset}`)
    output.push(segment.uri)
  }
  if (playlist.trailingDiscontinuity) output.push('#EXT-X-DISCONTINUITY')
  output.push('#EXT-X-ENDLIST', '')
  return { text: output.join('\n'), removed }
}

export function filterVod(playlist: HlsVod, playlistUrl: string) {
  const { segments } = playlist
  const dropped = smartAdIndices(segments, playlistUrl)
  if (!dropped.size || dropped.size === segments.length) return
  const kept: HlsSegment[] = []
  const headers = [...playlist.headers]
  const removed: Interval[] = []
  let total = 0
  let pending = false
  let synthesizedIv = false
  for (const [index, segment] of segments.entries()) {
    pending ||= segment.discontinuity
    const start = Math.round(total / 1000) / 1000
    total += segment.micros
    const end = Math.round(total / 1000) / 1000
    if (end <= start) return
    if (dropped.has(index)) {
      pending = true
      const previous = removed.at(-1)
      if (previous?.end === start) previous.end = end
      else removed.push({ start, end })
      continue
    }
    const key = segment.implicitIv && removed.length
      ? segment.key + ',IV=0x' + (playlist.sequence + index).toString(16).padStart(32, '0') : segment.key
    synthesizedIv ||= key !== segment.key
    const tags = dropped.has(index - 1) ? segment.tags.filter(tag => tag !== '#EXT-X-CUE-IN') : segment.tags
    kept.push({ ...segment, key, tags, implicitIv: segment.implicitIv && key === segment.key, discontinuity: pending && kept.length > 0 })
    pending = false
  }
  if (synthesizedIv) {
    const version = headers.findIndex(line => line.startsWith('#EXT-X-VERSION:'))
    if (version < 0) headers.splice(1, 0, '#EXT-X-VERSION:2')
    else if (Number(headers[version].slice('#EXT-X-VERSION:'.length)) < 2) headers[version] = '#EXT-X-VERSION:2'
  }
  return { ...playlist, headers, segments: kept, removed }
}

export function originalTime(time: number, removed: Interval[]) {
  for (const { start, end } of removed) {
    if (time < start) break
    time += end - start
  }
  return time
}

export function effectiveTime(time: number, removed: Interval[]) {
  let result = time
  for (const { start, end } of removed) {
    if (time <= start) break
    result -= Math.min(time, end) - start
  }
  return result
}

function variantAttributes(line: string) {
  return new Map([...line.slice(line.indexOf(':') + 1).matchAll(/([A-Z0-9-]+)=("[^"]*"|[^,]+)/g)]
    .map(([, key, value]) => [key, value.replace(/^"|"$/g, '')]))
}

const audioCodecs = new Set(heuristics.audioCodecs)

export function hlsVideoVariants(text: string, base: string) {
  const lines = trimPlaylistStart(text).split(/\r?\n/).filter(Boolean)
  const variants = new Map<string, boolean>()
  if (lines[0] !== '#EXTM3U' || lines.some(line => /^#(?:EXTINF:|EXT-X-(?:DEFINE|SESSION-KEY):)/.test(line))) return variants
  const resolve = (uri: string | undefined) => {
    if (!uri || uri.startsWith('#') || /\s/.test(uri)) return
    try { return new URL(uri, base).href } catch { return }
  }
  const audio = lines.filter(line => line.startsWith('#EXT-X-MEDIA:')).map(variantAttributes)
    .filter(entry => entry.get('TYPE') === 'AUDIO' && entry.has('URI'))
  const audioUrls = new Set(audio.map(entry => resolve(entry.get('URI'))))
  const audioGroups = new Set(audio.map(entry => entry.get('GROUP-ID')).filter(group => group !== undefined))
  for (const [index, line] of lines.entries()) {
    if (!line.startsWith('#EXT-X-STREAM-INF:')) continue
    const uri = resolve(lines[index + 1])
    if (!uri) return new Map<string, boolean>()
    const entry = variantAttributes(line)
    const codecs = entry.get('CODECS')?.split(',')
    if (audioUrls.has(uri) || (!entry.has('RESOLUTION') && !entry.has('VIDEO') &&
      codecs?.every(codec => audioCodecs.has(codec.trim().toLowerCase().split('.')[0])))) continue
    variants.set(uri, variants.get(uri) !== false && !audioGroups.has(entry.get('AUDIO') ?? ''))
  }
  return variants
}
