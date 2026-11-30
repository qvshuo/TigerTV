import { createPlayer, definePlayerFeature, fullscreenFeature, type MediaFullscreenState } from '@videojs/html'
import '@videojs/html/video/skin'
import '@videojs/html/ui/playback-rate-button'
import '@videojs/html/ui/playback-rate-radio-group'
import { VideoSkinElement, videoFeatures } from '@videojs/html/video'
import markup from './player-skin.html?raw'

function supportsElementFullscreen() {
  const doc = document as Document & { webkitFullscreenEnabled?: boolean }
  return Boolean(doc.fullscreenEnabled || doc.webkitFullscreenEnabled)
}

function fullscreenHost(container: Element | null | undefined) {
  if (!container) return null
  const root = container.getRootNode()
  return root instanceof ShadowRoot ? root.host : container
}

const webFullscreenFeature = definePlayerFeature({
  name: 'fullscreen',
  state: ({ target, set }): MediaFullscreenState => ({
    isFullscreen: false,
    fullscreenAvailability: 'unavailable',
    async requestFullscreen() {
      const { media, container } = target()
      const webkitMedia = media as unknown as {
        webkitPresentationMode?: string
        webkitSetPresentationMode?: (mode: string) => void
      }
      if (webkitMedia.webkitPresentationMode === 'picture-in-picture' && typeof webkitMedia.webkitSetPresentationMode === 'function') {
        webkitMedia.webkitSetPresentationMode('inline')
      } else if (document.pictureInPictureElement) {
        await document.exitPictureInPicture().catch(() => {})
      }
      const host = fullscreenHost(container)
      if (!host) return
      host.setAttribute('data-web-fullscreen', '')
      set({ isFullscreen: true })
    },
    async exitFullscreen() {
      fullscreenHost(target().container)?.removeAttribute('data-web-fullscreen')
      set({ isFullscreen: false })
    },
  }),
  attach({ target, signal, set }) {
    const host = fullscreenHost(target.container)
    set({
      fullscreenAvailability: host ? 'available' : 'unsupported',
      isFullscreen: Boolean(host?.hasAttribute('data-web-fullscreen')),
    })
    signal.addEventListener('abort', () => {
      if (!host?.isConnected) host?.removeAttribute('data-web-fullscreen')
    }, { once: true })
  },
})

const { PlayerElement } = createPlayer({
  features: videoFeatures.map(feature =>
    feature === fullscreenFeature && !supportsElementFullscreen() ? webFullscreenFeature : feature
  ) as unknown as typeof videoFeatures,
})

export class TigerVideoPlayer extends PlayerElement {}

export class TigerVideoSkin extends VideoSkinElement {
  static override readonly template = document.createElement('template')
  static {
    this.template.innerHTML = markup
  }
}

declare global {
  interface HTMLElementTagNameMap {
    'tiger-video-player': TigerVideoPlayer
    'tiger-video-skin': TigerVideoSkin
  }
}

customElements.define('tiger-video-player', TigerVideoPlayer)
customElements.define('tiger-video-skin', TigerVideoSkin)
