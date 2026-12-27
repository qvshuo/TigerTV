import { fetchCatalogDetail, searchCatalog } from './catalog.ts'
import { libraryResponse } from './library.ts'
import { listSubscriptions, namespace } from './database.ts'
import { progress, tick } from './queue.ts'
import { state, updateSettings, updateSubscription, type Command } from './subscriptions.ts'

const json = (body: unknown, status = 200) => Response.json(body, { status, headers: { 'Cache-Control': 'no-store' } })
const fail = (message: string, status = 400) => json({ message }, status)

async function api(req: Request, path: string): Promise<Response> {
  if (path === '/api/library' || path.startsWith('/api/library/') || path.startsWith('/api/media/')) {
    return libraryResponse(req, path, namespace, () => listSubscriptions.all())
  }
  if (path === '/api/progress' && req.method === 'GET') return json(progress())
  if (req.method === 'GET') {
    if (path === '/api/state') return json(await state())
    const detail = /^\/api\/state\/(\d+)$/.exec(path)
    if (detail) return json(await state(Number(detail[1])))
  }
  const site = req.headers.get('sec-fetch-site')
  const sameOrigin = site === null ? req.headers.get('origin') === new URL(req.url).origin : site === 'same-origin'
  if (req.method !== 'POST' || req.headers.get('content-type') !== 'application/json' || !sameOrigin) {
    return fail('请求被拒绝，请检查访问地址', 403)
  }
  const input = await req.json() as Command & { query?: string; mediaDir?: unknown }
  switch (path) {
    case '/api/search':
      if (!input.query?.trim() || input.query.length > 100) return fail('请输入剧名')
      return json(await searchCatalog(input.query.trim(), req.signal))
    case '/api/episodes': {
      if (!input.site || !Number.isSafeInteger(input.vod)) return fail('请选择资源')
      const info = await fetchCatalogDetail(input.site, input.vod!, req.signal)
      return json(info.episodes)
    }
    case '/api/settings': {
      const error = updateSettings(input)
      return error ? fail(error) : json(await state())
    }
    default: {
      const error = await updateSubscription(path.slice('/api/'.length), input)
      return error ? fail(error) : json(await state(undefined, input))
    }
  }
}

Bun.serve({
  hostname: '0.0.0.0',
  port: Number(Bun.env.PORT || 4390),
  idleTimeout: 120,
  maxRequestBodySize: 16384,
  async fetch(req) {
    const { pathname } = new URL(req.url)
    if (pathname === '/health') return new Response('ok')
    if (pathname.startsWith('/api/')) {
      try {
        return await api(req, pathname)
      } catch {
        return fail('暂时无法获取资源，请稍后重试', 503)
      }
    }
    if (pathname !== '/' && !/^\/(?:assets\/(?!\.\.?$)[A-Za-z0-9_-][\w.-]*|icon-192\.png)$/.test(pathname)) {
      return new Response(null, { status: 404 })
    }
    const file = Bun.file('dist' + (pathname === '/' ? '/index.html' : pathname))
    if (!await file.exists()) return new Response(null, { status: 404 })
    return new Response(file)
  },
})

tick()
setInterval(tick, 5000)
