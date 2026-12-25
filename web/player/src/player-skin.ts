import productDefaults from '../../../shared/product-defaults.json' with { type: 'json' }
import { createPlayer, definePlayerFeature, fullscreenFeature, type MediaFullscreenState } from '@videojs/html'
import '@videojs/html/video/skin'
import '@videojs/html/ui/playback-rate-button'
import '@videojs/html/ui/playback-rate-radio-group'
import { VideoSkinElement, videoFeatures } from '@videojs/html/video'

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

function playbackSkin() {
  const template = VideoSkinElement.template!.cloneNode(true) as HTMLTemplateElement
  const content = template.content
  content.querySelector<HTMLElement>('media-container')!.style.setProperty('--media-scale', '1')
  const settings = content.querySelector('.video-controls-settings-button')!
  const menu = content.getElementById(settings.getAttribute('commandfor')!)!
  const speed = menu.querySelector('media-playback-rate-radio-group')!
  const menuContent = menu.querySelector('media-menu-content')!
  speed.setAttribute('rates', productDefaults.playbackSpeeds.join(' '))
  menuContent.replaceChildren(speed)

  for (const button of [settings, ...content.querySelectorAll('media-cast-button, media-airplay-button')]) {
    content.querySelector(`media-tooltip[trigger="${button.id}"]`)?.remove()
  }
  content.querySelectorAll('media-cast-button, media-airplay-button').forEach(button => button.remove())
  settings.insertAdjacentHTML('beforebegin', `
    <media-playback-rate-button class="media-button" id="playback-rate-trigger" commandfor="${menu.id}" label="倍速">
      <media-icon name="speed" class="media-button-icon"></media-icon>
    </media-playback-rate-button>
    <media-tooltip trigger="playback-rate-trigger" side="top" class="media-popup media-popup-safe-area media-popup-transition media-popup-surface media-tooltip">
      <media-tooltip-label></media-tooltip-label>
    </media-tooltip>
  `)
  settings.remove()
  return template
}

export class TigerVideoSkin extends VideoSkinElement {
  static override readonly template = playbackSkin()
}

declare global {
  interface HTMLElementTagNameMap {
    'tiger-video-player': TigerVideoPlayer
    'tiger-video-skin': TigerVideoSkin
  }
}

customElements.define('tiger-video-player', TigerVideoPlayer)
customElements.define('tiger-video-skin', TigerVideoSkin)
