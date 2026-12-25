import { createHash } from 'node:crypto'
import { readdirSync, readFileSync } from 'node:fs'
import { defineConfig, type Plugin } from 'vite'
import { svelte, vitePreprocess } from '@sveltejs/vite-plugin-svelte'

function developmentMetadata(): Plugin {
  return {
    name: 'tigertv-development-metadata',
    apply: 'serve',
    async configureServer(server) {
      const { configuredMetadata, metadataPrefix } = await import('./server/metadata.ts')
      const metadata = await configuredMetadata()
      server.middlewares.use(async (request, response, next) => {
        if (!request.url?.startsWith(metadataPrefix)) return next()
        const cancel = new AbortController()
        response.once('close', () => cancel.abort())
        const headers: Record<string, string> = {}
        if (request.headers.origin) headers.Origin = request.headers.origin
        const encoding = request.headers['accept-encoding']
        if (typeof encoding === 'string') headers['Accept-Encoding'] = encoding
        const cacheControl = request.headers['cache-control']
        if (typeof cacheControl === 'string') headers['Cache-Control'] = cacheControl
        try {
          const result = await metadata(new Request(new URL(request.url, 'http://localhost'), {
            method: request.method, headers, signal: cancel.signal,
          }))
          response.writeHead(result.status, Object.fromEntries(result.headers))
          response.end(Buffer.from(await result.arrayBuffer()))
        } catch (error) { next(error) }
      })
    },
  }
}

function appShell(): Plugin {
  return {
    name: 'tigertv-app-shell',
    apply: 'build',
    enforce: 'post',
    generateBundle(_, bundle) {
      const shellAssets = new Set(Object.keys(bundle).filter(file => file.endsWith('.css')))
      function include(file: string) {
        const chunk = bundle[file]
        if (chunk?.type !== 'chunk' || shellAssets.has(file)) return
        shellAssets.add(file)
        for (const dependency of chunk.imports) include(dependency)
      }
      for (const chunk of Object.values(bundle)) {
        if (chunk.type === 'chunk' && chunk.isEntry) include(chunk.fileName)
      }
      const assets = [...shellAssets].sort()
      const publicFiles = readdirSync(new URL('public/', import.meta.url), { withFileTypes: true })
        .filter(entry => entry.isFile())
        .map(entry => entry.name)
        .sort()
      const hash = createHash('sha256').update(JSON.stringify(assets))
      for (const path of ['index.html', ...publicFiles.map(file => `public/${file}`)]) {
        hash.update(readFileSync(new URL(path, import.meta.url)))
      }
      const revision = hash.digest('hex').slice(0, 12)
      const files = ['index.html', ...publicFiles, ...assets]
      this.emitFile({ type: 'asset', fileName: 'sw.js', source: `
const prefix = 'tigertv-shell-' + self.registration.scope + '-';
const name = prefix + '${revision}';
const shell = new URL('index.html', self.registration.scope).href;
const files = ${JSON.stringify(files)}.map(path => new URL(path, self.registration.scope).href);
const scope = new URL(self.registration.scope);
const scopedCaches = () => caches.keys().then(keys => keys.filter(key => key.startsWith(prefix)));
self.addEventListener('install', event => {
  event.waitUntil(caches.open(name).then(cache => cache.addAll(files.map(url => new Request(url, { cache: 'reload' })))));
});
self.addEventListener('message', event => {
  if (event.data === 'activate-shell') event.waitUntil(self.skipWaiting());
});
self.addEventListener('activate', event => {
  event.waitUntil(scopedCaches().then(keys => Promise.all(
    keys.filter(key => key !== name).slice(0, -1).map(key => caches.delete(key))
  )));
});
self.addEventListener('fetch', event => {
  const { request } = event;
  if (request.method !== 'GET' || request.url === self.location.href) return;
  const url = new URL(request.url);
  if (url.origin !== scope.origin) return;
  if (request.mode === 'navigate' && (url.pathname === scope.pathname || url.pathname === new URL(shell).pathname)) {
    event.respondWith(fetch(request).catch(async error => {
      const cache = await caches.open(name);
      const cached = await cache.match(shell);
      if (cached) return cached;
      throw error;
    }));
  } else if (files.includes(request.url)) {
    event.respondWith(caches.open(name).then(cache => cache.match(request)).then(response => response || fetch(request)));
  } else if (url.pathname.startsWith(scope.pathname + 'assets/')) {
    event.respondWith(scopedCaches().then(async keys => {
      for (const key of keys) {
        const cached = await (await caches.open(key)).match(request);
        if (cached) return cached;
      }
      return fetch(request);
    }));
  }
});`
      })
    },
  }
}

function trimVideoJsLocales(): Plugin {
  const suffix = '@videojs/core/dist/default/core/i18n/load-locale.js'
  let matched = false
  let isBuild = false
  return {
    name: 'tigertv-trim-videojs-locales',
    configResolved(config) {
      isBuild = config.command === 'build'
    },
    transform(code, id) {
      if (!id.replace(/\\/g, '/').endsWith(suffix)) return null
      const replaced = code.replace(
        /const loaders = \{[\s\S]*?\};/,
        'const loaders = {\n\t"zh-cn": () => import("../../i18n/locales/zh-CN.js"),\n\tzh: () => import("../../i18n/locales/zh.js")\n};',
      )
      if (replaced === code) this.error('trimVideoJsLocales: loaders block not found in @videojs/core load-locale.js')
      matched = true
      return replaced
    },
    buildEnd(err) {
      if (isBuild && !err && !matched) {
        this.error('trimVideoJsLocales: @videojs/core load-locale.js was not transformed')
      }
    },
  }
}

export default defineConfig({
  root: 'player',
  base: './',
  // The full HLS engine is loaded on demand and currently builds to 578 kB.
  build: { chunkSizeWarningLimit: 600 },
  plugins: [svelte({ configFile: false, preprocess: vitePreprocess() }), trimVideoJsLocales(), appShell(), developmentMetadata()],
})
