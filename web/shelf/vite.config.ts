import { defineConfig } from 'vite'
import { svelte, vitePreprocess } from '@sveltejs/vite-plugin-svelte'

export default defineConfig({
  root: 'shelf',
  publicDir: false,
  plugins: [svelte({ configFile: false, preprocess: vitePreprocess() })],
})
