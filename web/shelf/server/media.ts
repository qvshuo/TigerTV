import { readBytes } from '../../common/http.ts'
import { closeSync, existsSync, mkdirSync, mkdtempSync, openSync, readFileSync, readSync, renameSync, rmSync, statSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import productDefaults from '../../../shared/product-defaults.json' with { type: 'json' }
import {
  filterVod,
  hlsVideoVariants,
  isAdDuration,
  isEncryptedSegment,
  parseHlsAttributes,
  parseHlsVod,
  trimPlaylistStart,
} from '../../common/hls.ts'
import type { Candidate } from './catalog.ts'

type Progress = (completed: number, total: number) => void

type Video = {
  samplePath?: string
  samplePts?: number
  url: string
  pixels: number
  rate: number
  duration: number
  videoDuration?: number
  audioDuration?: number
  signature: string
  segments: string[]
  durations: number[]
  remotePlaylist?: string
}

export function isValidTsPacket(bytes: Uint8Array): boolean {
  return bytes.length >= 188 && bytes[0] === 0x47 && (bytes.length < 376 || bytes[188] === 0x47)
}

export function shouldRemoveInsertedWindow(beforeSignature: string, afterSignature: string, midSignature: string): boolean {
  return Boolean(beforeSignature && afterSignature && midSignature &&
    beforeSignature === afterSignature && midSignature !== beforeSignature)
}

const httpUrl = /^https?:\/\/[^\s"\\]+$/
const remoteOptions = ['-protocol_whitelist', 'http,https,tcp,tls,crypto', '-rw_timeout', '15000000']
const ffmpegTimeoutMs = 4 * 3600_000
const ffprobeTimeoutMs = 60_000

async function runTool(args: string[], timeoutMs: number, signal?: AbortSignal): Promise<string> {
  signal?.throwIfAborted()
  const proc = Bun.spawn(args, { stdout: 'pipe', stderr: 'ignore' })
  let timedOut = false
  const timer = setTimeout(() => {
    timedOut = true
    proc.kill()
  }, timeoutMs)
  const onAbort = () => proc.kill()
  signal?.addEventListener('abort', onAbort, { once: true })
  try {
    const output = await new Response(proc.stdout).text()
    const exitCode = await proc.exited
    if (timedOut) throw new Error('timeout')
    signal?.throwIfAborted()
    if (exitCode !== 0) throw new Error(args[0])
    return output.trim()
  } finally {
    clearTimeout(timer)
    signal?.removeEventListener('abort', onAbort)
  }
}

async function probe(url: string, local = false, signal?: AbortSignal, allowHls = false): Promise<Video> {
  const output = await runTool([
    'ffprobe', '-v', 'error',
    ...(local ? ['-protocol_whitelist', 'file'] : remoteOptions),
    '-show_entries', 'stream=codec_type,codec_name,width,height,pix_fmt,avg_frame_rate,sample_rate,channels,duration:format=duration,bit_rate,format_name',
    '-of', 'json', url,
  ], ffprobeTimeoutMs, signal)
  const parsed = JSON.parse(output) as {
    streams?: {
      codec_type?: string
      codec_name?: string
      width?: number
      height?: number
      pix_fmt?: string
      avg_frame_rate?: string
      sample_rate?: string
      channels?: number
      duration?: string
    }[]
    format?: { duration?: string; bit_rate?: string; format_name?: string }
  }
  const streams = parsed.streams ?? []
  const audio = streams.find(stream => stream.codec_type === 'audio')
  if (!audio) throw new Error('no audio')
  const video = streams.find(stream => stream.codec_type === 'video')
  if (!video || (video.codec_name !== 'h264' && video.codec_name !== 'hevc')) throw new Error('codec')
  const format = parsed.format ?? {}
  if (!allowHls && format.format_name === 'hls' && !url.split(/[?#]/, 1)[0].toLowerCase().endsWith('.m3u8')) {
    throw new Error('format')
  }
  const duration = Number(format.duration)
  if (!Number.isFinite(duration) || duration <= 0) throw new Error('duration')
  const videoDuration = Number(video.duration)
  const audioDuration = Number(audio.duration)
  const signature = [
    video.codec_name ?? '',
    `${video.width ?? 0}x${video.height ?? 0}`,
    video.pix_fmt ?? '',
    video.avg_frame_rate ?? '',
    audio.codec_name ?? '',
    audio.sample_rate ?? '',
    String(audio.channels ?? 0),
  ].join('|')
  return {
    url,
    pixels: Number(video.width ?? 0) * Number(video.height ?? 0),
    rate: Number(format.bit_rate ?? 0) || 0,
    duration,
    videoDuration: Number.isFinite(videoDuration) && videoDuration > 0 ? videoDuration : undefined,
    audioDuration: Number.isFinite(audioDuration) && audioDuration > 0 ? audioDuration : undefined,
    signature,
    segments: [],
    durations: [],
  }
}

export async function verifyExistingVideo(file: string, signal?: AbortSignal) {
  await probe(file, true, signal)
}

export function planHlsDownload(playlistText: string, playlistUrl: string): {
  urls: string[]
  durations: number[]
  remotePlaylist?: string
} | undefined {
  const playlist = parseHlsVod(playlistText)
  if (!playlist) return
  const vod = filterVod(playlist, playlistUrl) ?? playlist
  if (vod.segments.some(seg => seg.map || seg.byteRange || seg.tags.some(tag => tag.startsWith('#EXT-X-CUE')))) return
  const urls = vod.segments.map(seg => new URL(seg.uri, playlistUrl).href)
  if (!urls.every(url => httpUrl.test(url))) return
  let remotePlaylist: string | undefined
  if (vod.segments.some(isEncryptedSegment)) {
    const lines = [
      '#EXTM3U',
      '#EXT-X-VERSION:3',
      `#EXT-X-TARGETDURATION:${Math.ceil(Math.max(...vod.segments.map(seg => seg.micros / 1e6)))}`,
      `#EXT-X-MEDIA-SEQUENCE:${vod.sequence}`,
    ]
    let lastKey = ''
    for (const [index, segment] of vod.segments.entries()) {
      if (segment.discontinuity) lines.push('#EXT-X-DISCONTINUITY')
      if (segment.key !== lastKey) {
        lastKey = segment.key
        if (isEncryptedSegment(segment)) {
          const attrs = parseHlsAttributes(segment.key.slice(11))
          const rawUri = attrs?.get('URI')?.replace(/^"|"$/g, '')
          if (!attrs || !rawUri) return
          const keyUrl = new URL(rawUri, playlistUrl).href
          if (!httpUrl.test(keyUrl)) return
          const iv = attrs.get('IV')
          lines.push(`#EXT-X-KEY:METHOD=AES-128,URI="${keyUrl}"${iv ? `,IV=${iv}` : ''}`)
        } else {
          lines.push('#EXT-X-KEY:METHOD=NONE')
        }
      }
      lines.push(`#EXTINF:${segment.micros / 1e6},`, urls[index])
    }
    lines.push('#EXT-X-ENDLIST')
    remotePlaylist = lines.join('\n') + '\n'
  }
  return { urls, durations: vod.segments.map(seg => seg.micros / 1e6), remotePlaylist }
}

function readVideoPts(path: string): number | undefined {
  const bytes = new Uint8Array(256 * 188)
  let read: number
  let fd: number
  try {
    fd = openSync(path, 'r')
    try {
      read = readSync(fd, bytes, 0, bytes.byteLength, 0)
    } finally {
      closeSync(fd)
    }
  } catch {
    return undefined
  }
  return videoPts(bytes.subarray(0, read))
}

function videoPts(bytes: Uint8Array) {
  const limit = Math.min(256, Math.floor(bytes.length / 188))
  for (let i = 0; i < limit; i++) {
    const base = i * 188
    if (bytes[base] !== 0x47) return undefined
    if ((bytes[base + 1] & 64) === 0 || (bytes[base + 3] & 16) === 0) continue
    const start = (bytes[base + 3] & 32) !== 0 ? 5 + bytes[base + 4] : 4
    if (start + 14 > 188) continue
    const p = base + start
    if (bytes[p] !== 0 || bytes[p + 1] !== 0 || bytes[p + 2] !== 1) continue
    const streamId = bytes[p + 3]
    if (streamId < 0xe0 || streamId > 0xef || (bytes[p + 7] & 128) === 0) continue
    const t = p + 9
    const ticks =
      ((bytes[t] & 14) * 2 ** 29) +
      (bytes[t + 1] * 2 ** 22) +
      ((bytes[t + 2] & 254) * 2 ** 14) +
      (bytes[t + 3] * 2 ** 7) +
      (bytes[t + 4] >>> 1)
    return ticks / 90_000
  }
  return undefined
}

async function detectInsertedSegments(
  directory: string,
  durations: number[],
  starts: (number | undefined)[],
  signal?: AbortSignal,
): Promise<Set<number>> {
  const pathOf = (index: number) => join(directory, `${index}.ts`)
  const probeOf = async (path: string) => probe(path, true, signal)
  const removed = new Set<number>()
  let removedSeconds = 0
  for (let index = 1; index < starts.length - 1; index++) {
    if (removed.has(index - 1)) continue
    const previous = starts[index - 1]
    const reset = starts[index]
    if (previous === undefined || reset === undefined) continue
    const expected = previous + durations[index - 1]
    if (reset >= expected - 1) continue
    let length = 0
    for (let next = index + 1; next < starts.length; next++) {
      length += durations[next - 1]
      const stamp = starts[next]
      if (stamp === undefined) break
      if (Math.abs(stamp - expected) < 0.08 && isAdDuration(length) && Math.abs(stamp - reset - length) > 1) {
        const before = await probeOf(pathOf(index - 1))
        const after = await probeOf(pathOf(next))
        const mid = await probeOf(pathOf(index))
        if (shouldRemoveInsertedWindow(before.signature, after.signature, mid.signature)) {
          for (let k = index; k < next; k++) removed.add(k)
          removedSeconds += length
        }
        break
      }
      if (Math.abs(stamp - reset - length) > 0.15) break
    }
  }
  if (removed.size) {
    console.info(`[shelf:ad-filter] removed ${removed.size} segments (${removedSeconds.toFixed(1)}s)`)
  }
  return removed
}

async function fetchBounded(url: string, maxBytes: number, timeoutMs: number, signal?: AbortSignal): Promise<{ url: string; bytes: Uint8Array }> {
  const deadline = AbortSignal.timeout(timeoutMs)
  const response = await fetch(url, {
    redirect: 'follow',
    signal: signal ? AbortSignal.any([signal, deadline]) : deadline,
  })
  return { url: response.url || url, bytes: await readBytes(response, maxBytes) }
}

async function downloadWithRetry(url: string, dest: string, signal?: AbortSignal) {
  let lastError: unknown
  for (let attempt = 0; attempt < 3; attempt++) {
    try {
      const { bytes } = await fetchBounded(url, 128 * 1024 * 1024, 60_000, signal)
      if (!isValidTsPacket(bytes)) throw new Error('invalid ts segment')
      await Bun.write(dest + '.part', bytes)
      renameSync(dest + '.part', dest)
      return videoPts(bytes)
    } catch (error) {
      signal?.throwIfAborted()
      lastError = error
      if (attempt < 2) await Bun.sleep(500 * (attempt + 1))
    }
  }
  throw lastError
}

async function mapConcurrent<T, R>(items: T[], limit: number, fn: (item: T) => Promise<R>): Promise<R[]> {
  const out: R[] = new Array(items.length)
  let cursor = 0
  await Promise.all(Array.from({ length: Math.min(limit, items.length) }, async () => {
    while (true) {
      const index = cursor++
      if (index >= items.length) break
      out[index] = await fn(items[index])
    }
  }))
  return out
}

async function resolveVariants(url: string, workDir: string, master = true, signal?: AbortSignal): Promise<Video[]> {
  if (!httpUrl.test(url)) throw new Error('url')
  if (master && !url.split(/[?#]/, 1)[0].toLowerCase().endsWith('.m3u8')) return [await probe(url, false, signal)]
  const { url: resolvedUrl, bytes } = await fetchBounded(url, 8 * 1024 * 1024, 15_000, signal)
  const text = trimPlaylistStart(new TextDecoder().decode(bytes))
  if (!text.startsWith('#EXTM3U')) throw new Error('format')
  if (master && text.includes('#EXT-X-STREAM-INF')) {
    const entries = [...hlsVideoVariants(text, resolvedUrl)].filter(([, allowed]) => allowed).map(([variantUrl]) => variantUrl)
    const nested = await mapConcurrent(entries, 3, async variantUrl => {
      try {
        return await resolveVariants(variantUrl, workDir, false, signal)
      } catch {
        signal?.throwIfAborted()
        return []
      }
    })
    return nested.flat()
  }
  const plan = planHlsDownload(text, resolvedUrl)
  if (!plan) throw new Error('unsupported')
  const duration = plan.durations.reduce((sum, value) => sum + value, 0)
  if (plan.remotePlaylist) {
    const sample = await probe(resolvedUrl, false, signal, true)
    return [{ ...sample, duration, remotePlaylist: plan.remotePlaylist }]
  }
  const samplePath = join(workDir, `probe-${crypto.randomUUID()}.ts`)
  const { bytes: firstBytes } = await fetchBounded(plan.urls[0], 64 * 1024 * 1024, 25_000, signal)
  writeFileSync(samplePath, firstBytes)
  const sample = await probe(samplePath, true, signal)
  if (sample.duration > plan.durations[0] + 2) throw new Error('duration')
  return [{ ...sample, samplePath, samplePts: videoPts(firstBytes), url: resolvedUrl, duration, segments: plan.urls, durations: plan.durations }]
}

async function remux(outputPath: string, inputArgs: string[], signal?: AbortSignal): Promise<void> {
  await runTool([
    'ffmpeg', '-nostdin', '-y', '-v', 'error', '-xerror',
    ...inputArgs, '-map', '0:v:0', '-map', '0:a', '-c', 'copy', '-f', 'matroska', outputPath,
  ], ffmpegTimeoutMs, signal)
}

async function packageSegments(
  directory: string, tempFile: string, workDir: string, signal?: AbortSignal,
  durations = readFileSync(join(directory, 'ready'), 'utf8').trim().split('\n').map(Number),
  starts = durations.map((_, i) => readVideoPts(join(directory, i + '.ts'))),
) {
  if (!durations.length || !durations.every(value => Number.isFinite(value) && value > 0)) {
    throw new Error('durations')
  }
  const removed = await detectInsertedSegments(directory, durations, starts, signal)
  const expected = durations.reduce((sum, value, index) => removed.has(index) ? sum : sum + value, 0)
  const localPlaylist = join(workDir, 'local.m3u8')
  const lines = [
    '#EXTM3U',
    '#EXT-X-VERSION:3',
    `#EXT-X-TARGETDURATION:${Math.ceil(Math.max(...durations))}`,
  ]
  for (const [index, duration] of durations.entries()) {
    if (removed.has(index)) continue
    lines.push(`#EXTINF:${duration},`, join(directory, `${index}.ts`))
  }
  lines.push('#EXT-X-ENDLIST')
  writeFileSync(localPlaylist, lines.join('\n') + '\n')
  await remux(tempFile, ['-protocol_whitelist', 'file', '-i', localPlaylist], signal)
  const actual = await probe(tempFile, true, signal)
  if (Math.abs(actual.duration - expected) >= 2) throw new Error('duration mismatch')
  if (actual.duration >= 10 && actual.videoDuration && actual.audioDuration &&
      Math.abs(actual.videoDuration - actual.audioDuration) > Math.max(5, actual.duration * 0.15)) {
    throw new Error('stream duration mismatch')
  }
  return actual
}

async function downloadSegments(video: Video, tempFile: string, workDir: string, progress: Progress, signal?: AbortSignal) {
  const directory = tempFile + '.segments'
  const manifest = join(directory, 'manifest')
  const fingerprint = new Bun.CryptoHasher('sha256').update(JSON.stringify([video.segments, video.durations])).digest('hex')
  const resume = existsSync(manifest) && readFileSync(manifest, 'utf8') === fingerprint
  if (!resume) {
    rmSync(directory, { recursive: true, force: true })
    mkdirSync(directory)
    writeFileSync(manifest, fingerprint)
  }
  const cancel = new AbortController()
  const active = signal ? AbortSignal.any([signal, cancel.signal]) : cancel.signal
  const total = video.segments.length
  if (video.samplePath) {
    await Bun.write(join(directory, '0.part'), Bun.file(video.samplePath))
    renameSync(join(directory, '0.part'), join(directory, '0.ts'))
  }
  const pending: number[] = []
  const starts: (number | undefined)[] = [video.samplePts]
  for (let i = video.samplePath ? 1 : 0; i < total; i++) {
    const file = join(directory, i + '.ts')
    if (resume && existsSync(file)) starts[i] = readVideoPts(file)
    else pending.push(i)
  }
  let completed = total - pending.length
  let cursor = 0
  progress(completed, total)
  const workers = Math.min(productDefaults.hlsPrefetchConcurrency, pending.length)
  const tasks = Array.from({ length: workers }, async () => {
    while (cursor < pending.length) {
      active.throwIfAborted()
      const index = pending[cursor++]
      starts[index] = await downloadWithRetry(video.segments[index], join(directory, index + '.ts'), active)
      progress(++completed, total)
    }
  })
  try {
    await Promise.all(tasks)
  } catch (error) {
    cancel.abort()
    await Promise.allSettled(tasks)
    throw error
  }
  writeFileSync(join(directory, 'ready'), video.durations.join('\n'))
  return packageSegments(directory, tempFile, workDir, signal, video.durations, starts)
}

export async function acquireVideo(sources: Candidate[], outputFile: string, progress: Progress, signal?: AbortSignal): Promise<number> {
  const tempFile = `${outputFile}.part`
  const segmentsDir = `${tempFile}.segments`
  const workDir = mkdtempSync(join(tmpdir(), 'shelf-'))
  try {
    if (existsSync(join(segmentsDir, 'ready'))) {
      try {
        await packageSegments(segmentsDir, tempFile, workDir, signal)
        renameSync(tempFile, outputFile)
        rmSync(segmentsDir, { recursive: true, force: true })
        return statSync(outputFile).size
      } catch {
        signal?.throwIfAborted()
        rmSync(segmentsDir, { recursive: true, force: true })
        rmSync(tempFile, { force: true })
      }
    }
    const seen = new Set<string>()
    const groups = [true, false].map(flag => sources.filter(item => {
      if (item.preferred !== flag || seen.has(item.url)) return false
      seen.add(item.url)
      return true
    }))
    for (const group of groups) {
      const nested = await mapConcurrent(group, 3, async candidate => {
        try {
          return await resolveVariants(candidate.url, workDir, true, signal)
        } catch {
          signal?.throwIfAborted()
          return []
        }
      })
      const videos = nested.flat().sort((a, b) => (b.pixels - a.pixels) || (b.rate - a.rate))
      for (const video of videos) {
        try {
          progress(0, 0)
          let packaged: Video | undefined
          if (video.remotePlaylist) {
            const remotePath = join(workDir, 'remote.m3u8')
            writeFileSync(remotePath, video.remotePlaylist)
            await remux(tempFile, ['-protocol_whitelist', 'file,http,https,tcp,tls,crypto', '-rw_timeout', '15000000', '-i', remotePath], signal)
          } else if (!video.segments.length) {
            await remux(tempFile, [...remoteOptions, '-i', video.url], signal)
          } else {
            packaged = await downloadSegments(video, tempFile, workDir, progress, signal)
          }
          const actual = packaged ?? await probe(tempFile, true, signal)
          if (!video.segments.length && Math.abs(actual.duration - video.duration) >= 2) throw new Error('duration mismatch')
          if (actual.duration >= 10 && actual.videoDuration && actual.audioDuration &&
              Math.abs(actual.videoDuration - actual.audioDuration) > Math.max(5, actual.duration * 0.15)) {
            throw new Error('stream duration mismatch')
          }
          if (actual.pixels !== video.pixels) throw new Error('pixels mismatch')
          renameSync(tempFile, outputFile)
          rmSync(segmentsDir, { recursive: true, force: true })
          return statSync(outputFile).size
        } catch {
          signal?.throwIfAborted()
          if (existsSync(join(segmentsDir, 'ready'))) rmSync(segmentsDir, { recursive: true, force: true })
          rmSync(tempFile, { force: true })
        }
      }
    }
    throw new Error('no_candidate')
  } finally {
    rmSync(workDir, { recursive: true, force: true })
  }
}
