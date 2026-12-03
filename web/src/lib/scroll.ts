export function infiniteScroll(node: HTMLElement, onReach: () => void) {
  let active = onReach
  let raf = 0
  const observer = new IntersectionObserver(entries => {
    if (!entries[0]?.isIntersecting) return
    active()
    observer.unobserve(node)
    cancelAnimationFrame(raf)
    raf = requestAnimationFrame(() => observer.observe(node))
  }, { rootMargin: '200px' })
  observer.observe(node)
  return {
    update(next: () => void) { active = next },
    destroy() {
      cancelAnimationFrame(raf)
      observer.disconnect()
    },
  }
}
