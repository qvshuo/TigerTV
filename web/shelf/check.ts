import { statSync, unlinkSync } from 'node:fs'
import { ensureWorkFolder } from './server/storage.ts'
import { Database } from 'bun:sqlite'
import assert from 'node:assert/strict'

const base = 'http://127.0.0.1:4390'
const server = 'http://127.0.0.1:18991'
const folder = '/media/Fixture'
const firstPath = folder + '/第1集.mkv'
ensureWorkFolder('Fixture', { title: 'Fixture', year: '2026', site: 'selected', vod: 1 })
await Bun.write(firstPath, '')
let year = '2026'
let count = 2
let unavailable = false
let conflicting = false
let alternateRequests = 0
const clip = Bun.spawnSync(['ffmpeg', '-v', 'error', '-f', 'lavfi', '-i', 'testsrc2=size=320x180:rate=25',
  '-f', 'lavfi', '-i', 'sine=frequency=300', '-t', '4', '-c:v', 'libx264', '-g', '50', '-c:a', 'aac',
  '-hls_time', '2', '-hls_list_size', '0', '/tmp/clip.m3u8'])
assert.equal(clip.exitCode, 0)
const mock = Bun.serve({
  hostname: '127.0.0.1', port: 18991,
  async fetch(req) {
    const { pathname } = new URL(req.url)
    if (pathname.startsWith('/clip')) return new Response(Bun.file('/tmp' + pathname))
    if (pathname === '/alternate') alternateRequests++
    if (unavailable) return new Response(null, { status: 503 })
    const urls = Array.from({ length: count }, (_, n) => (n === 2 ? '20261029 上' : '第' + (n + 1) + '集') + '$' + server + '/clip.m3u8')
    urls.push('无效条目$not-media')
    if (conflicting) urls.push(...urls.map(url => url + '?other'))
    return Response.json({ code: 1, total: 1, page: 1, pagecount: 1, list: [{
      vod_id: 1, vod_name: 'Fixture', vod_year: year, vod_play_from: 'test', vod_play_url: urls.join('#'),
    }] })
  },
})
await Bun.write('/tmp/sources.json', JSON.stringify({ api_site: {
  alternate: { name: '🎬Other', api: server + '/alternate' },
  selected: { name: '🎬Chosen', api: server + '/selected' },
} }))
async function api(action: string, input?: object) {
  const response = await fetch(base + '/api/' + action, input ? {
    method: 'POST', headers: { Origin: base, 'Content-Type': 'application/json' }, body: JSON.stringify(input),
  } : {})
  const body = await response.text()
  assert(response.ok, action + ' ' + body)
  return JSON.parse(body)
}
async function waitFor(test: () => Promise<boolean>) {
  for (let i = 0; i < 120; i++) {
    await Bun.sleep(200)
    if (await test()) return
  }
  throw new Error('timeout')
}
const start = () => Bun.spawn(['bun', 'server/server.ts'], { stderr: 'inherit', env: { ...process.env, SHELF_SOURCES: '/tmp/sources.json' } })
let app = start()
try {
  await waitFor(() => fetch(base + '/health').then(r => r.ok, () => false))
  const results = await api('search', { query: 'Fixture' })
  const chosen = results[0].sources.find((entry: { site: string }) => entry.site === 'selected')
  assert(chosen)
  const baseline = alternateRequests
  assert.deepEqual(await api('episodes', chosen), ['第1集', '第2集'])
  const first = (await api('subscribe', chosen)).subscriptions[0]
  assert.equal(first.episodes.length, 2)
  assert.deepEqual(first.episodes.map((ep: { status: string }) => ep.status), ['retry', 'pending'])
  assert.equal(first.pending, 2)
  assert.equal(first.status, 'active')
  assert.equal(first.due - first.checked, 3600)
  const db = new Database('/data/shelf.db')
  let id = first.id
  const item = async () => (await api('state/' + id)).subscriptions[0]
  const saved = (value: { episodes: { status: string }[] }) => value.episodes.filter(ep => ep.status === 'saved').length
  assert.equal((await api('state')).subscriptions[0].episodes, undefined)
  await waitFor(async () => {
    const current = await item()
    return current.retries === 1 && saved(current) === 1
  })
  assert.equal(statSync(firstPath).size, 0)
  app.kill()
  await app.exited
  unlinkSync(firstPath)
  app = start()
  await waitFor(() => fetch(base + '/health').then(r => r.ok, () => false))
  await api('retry', { id: first.id })
  await waitFor(async () => (await item()).pending === 0)
  assert(statSync(firstPath).size > 0)
  assert.equal(saved(await item()), 2)
  count++
  await api('check', { id: first.id })
  await waitFor(async () => saved(await item()) === 3)
  assert(statSync(folder + '/20261029 上.mkv').size > 0)
  const [work] = await api('library')
  assert.equal(work.title, 'Fixture')
  const episodes = await api('library/' + work.id)
  assert.equal(episodes.length, 3)
  const media = base + episodes[0].url
  const head = await fetch(media, { method: 'HEAD' })
  assert.equal(Number(head.headers.get('content-length')), statSync(firstPath).size)
  const chunk = await fetch(media, { headers: { Range: 'bytes=10-19' } })
  assert.equal(chunk.status, 206)
  assert.equal((await chunk.arrayBuffer()).byteLength, 10)
  assert.equal((await fetch(media, { headers: { Range: 'bytes=999999999-' } })).status, 416)
  const original = statSync(firstPath).ino
  assert.equal((await item()).episodes[2].status, 'saved')
  unavailable = true
  db.run('UPDATE subscriptions SET last_new=unixepoch()-604800,due=0')
  await waitFor(async () => (await item()).lastError !== '')
  const failed = await item()
  assert.equal(failed.status, 'active')
  assert.equal(failed.due - failed.checked, 3600)
  unavailable = false
  count = 0
  await api('check', { id })
  assert.equal((await item()).status, 'active')
  count = 3
  conflicting = true
  await api('check', { id })
  assert.equal((await item()).status, 'active')
  conflicting = false
  await api('check', { id })
  assert.equal((await item()).status, 'ended')
  await api('resume', { id: first.id })
  await waitFor(async () => (await item()).status === 'active' && !(await api('progress')).checking)
  assert.equal(alternateRequests, baseline)
  assert.equal((await api('remove', { id: first.id })).subscriptions.length, 0)
  assert.equal(statSync(firstPath).ino, original)
  count = 4
  const fromSecond = (await api('subscribe', { ...chosen, episode: '第2集' })).subscriptions[0]
  id = fromSecond.id
  assert.deepEqual(fromSecond.episodes.map((ep: { status: string }) => ep.status), ['baseline', 'saving', 'pending', 'pending'])
  await waitFor(async () => saved(await item()) === 3)
  assert(statSync(folder + '/第4集.mkv').size > 0)
  assert.equal((await item()).episodes[0].status, 'baseline')
  assert.equal(statSync(firstPath).ino, original)
  unlinkSync(folder + '/第4集.mkv')
  assert.equal((await api('state')).subscriptions[0].id, fromSecond.id)
  assert.equal((await item()).missing, 1)
  assert.equal((await item()).pending, 0)
  await api('restore', { id: fromSecond.id })
  await waitFor(async () => saved(await item()) === 3)
  await api('remove', { id: fromSecond.id })
  const replacement = (await api('subscribe', { site: 'alternate', vod: 1 })).subscriptions[0]
  assert.equal(replacement.episodes[0].status, 'saving')
  assert.equal((await api('remove', { id: replacement.id })).subscriptions.length, 0)
  assert.equal(statSync(firstPath).ino, original)
  year = '2020'
  const remake = (await api('subscribe', chosen)).subscriptions[0]
  assert.equal(remake.folder, 'Fixture (2020)')
  await api('remove', { id: remake.id })
  assert.equal(statSync(firstPath).ino, original)
  console.log('PASS removal during save, file reuse and explicit recovery')
  console.log('PASS single-process Bun shelf: subscribe, check, retry, recovery, 7-day completion, resume, removal')
} finally {
  app.kill()
  mock.stop()
}
