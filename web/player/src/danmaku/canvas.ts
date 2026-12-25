import selectionRules from '../../../../shared/danmaku-selection.json' with { type: 'json' }
import type { Comment, Track } from './client.ts'

const render = selectionRules.render
const lifetime = render.lifetimeMs / 1000
type Active = { comment: Comment; text: string; colorHex: string; width: number; lane: number }
type Layout = {
  track: Track; ctx: CanvasRenderingContext2D; width: number; height: number; scale: number; font: number;
  time: number; cursor: number; widths: Map<string, number>; active: Active[]; lanes: (Active | undefined)[]
}
const layouts = new WeakMap<HTMLCanvasElement, Layout>()

export function fitsDanmaku(width: number, previous: number, incoming: number, elapsed: number, gap: number) {
  if (elapsed >= lifetime) return true
  const phase = elapsed / lifetime
  return phase * (width + previous) - previous >= gap &&
    width - (1 - phase) * (width + incoming) >= gap
}

function compactActive(active: Active[], cutoff: number) {
  let write = 0
  for (let read = 0; read < active.length; read++) {
    const item = active[read]
    if (item.comment.time > cutoff) active[write++] = item
  }
  active.length = write
}

export function drawComments(
  canvas: HTMLCanvasElement,
  track: Track | undefined,
  time: number,
  font: number,
  reset = false,
  status?: string,
  bounds?: { width: number; height: number },
) {
  const width = bounds?.width ?? canvas.clientWidth
  const height = bounds?.height ?? canvas.clientHeight
  const scale = Math.min(2, devicePixelRatio)
  const targetWidth = Math.round(width * scale)
  const targetHeight = Math.round(height * scale)
  const resized = canvas.width !== targetWidth || canvas.height !== targetHeight
  if (resized) {
    canvas.width = targetWidth
    canvas.height = targetHeight
  }
  let layout = layouts.get(canvas)
  const ctx = layout?.ctx ?? canvas.getContext('2d')
  if (!ctx) return Infinity
  ctx.setTransform(scale, 0, 0, scale, 0, 0)
  ctx.clearRect(0, 0, width, height)
  if (!width || !height || !font) { layouts.delete(canvas); return Infinity }
  if (resized || !layout || layout.font !== font) {
    ctx.font = `400 ${font}px system-ui, sans-serif`
    ctx.lineWidth = 2 * render.stroke
    ctx.lineJoin = 'round'
  }
  ctx.strokeStyle = '#000'
  if (status) {
    const x = (width - ctx.measureText(status).width) / 2
    ctx.strokeText(status, x, font * 1.3)
    ctx.fillStyle = '#fff'
    ctx.fillText(status, x, font * 1.3)
  }
  if (!track) { layouts.delete(canvas); return Infinity }
  const row = font * render.lineHeight
  const lanes = Math.max(1, Math.min(render.lanes, Math.floor(height / row)))
  if (!layout || layout.track !== track || layout.width !== width || layout.height !== height || layout.scale !== scale || layout.font !== font ||
      reset || time < layout.time || time - layout.time > 1.5) {
    let low = 0
    let high = track.comments.length
    while (low < high) {
      const mid = (low + high) >>> 1
      if (track.comments[mid].time < time - 2 * lifetime) low = mid + 1
      else high = mid
    }
    const widths = layout?.font === font ? layout.widths : new Map<string, number>()
    layout = { track, ctx, width, height, scale, font, time, cursor: low, widths, active: [], lanes: Array(lanes) }
    layouts.set(canvas, layout)
  }
  const state = layout
  const gap = font * render.gapEm
  while (state.cursor < track.comments.length && track.comments[state.cursor].time <= time) {
    const comment = track.comments[state.cursor++]
    if (comment.mode !== 1) continue
    compactActive(state.active, comment.time - lifetime)
    if (state.active.length >= render.visibleLimit) continue
    const text = comment.text.slice(0, 100)
    let size = state.widths.get(text)
    if (size === undefined) {
      size = ctx.measureText(text).width
      if (state.widths.size >= 256) state.widths.delete(state.widths.keys().next().value!)
      state.widths.set(text, size)
    }
    let lane = -1
    for (let i = 0; i < state.lanes.length; i++) {
      const previous = state.lanes[i]
      if (!previous || fitsDanmaku(width, previous.width, size, comment.time - previous.comment.time, gap)) {
        lane = i
        break
      }
    }
    if (lane < 0) continue
    const item: Active = { comment, text, colorHex: '#' + comment.color.toString(16).padStart(6, '0'), width: size, lane }
    state.lanes[lane] = item
    state.active.push(item)
  }
  compactActive(state.active, time - lifetime)
  state.time = time
  const baseY = font * 1.3
  let lastFill = ''
  for (let i = 0; i < state.active.length; i++) {
    const item = state.active[i]
    const x = width - (time - item.comment.time) / lifetime * (width + item.width)
    const y = baseY + item.lane * row
    ctx.strokeText(item.text, x, y)
    if (item.colorHex !== lastFill) {
      lastFill = item.colorHex
      ctx.fillStyle = lastFill
    }
    ctx.fillText(item.text, x, y)
  }
  let next = state.cursor
  while (next < track.comments.length && track.comments[next].mode !== 1) next++
  return state.active.length ? 0 : track.comments[next]?.time ?? Infinity
}
