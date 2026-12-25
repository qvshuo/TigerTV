export class LruCache<V> {
  private entries = new Map<string, { value: V; expiresAt?: number }>()

  constructor(private limit: number, private ttlMs?: number) {}

  get(key: string): V | undefined {
    const entry = this.entries.get(key)
    if (!entry) return undefined
    this.entries.delete(key)
    if (entry.expiresAt !== undefined && entry.expiresAt <= Date.now()) return undefined
    this.entries.set(key, entry)
    return entry.value
  }

  set(key: string, value: V, expiresAt = this.ttlMs !== undefined ? Date.now() + this.ttlMs : undefined) {
    this.entries.delete(key)
    this.entries.set(key, { value, expiresAt })
    if (this.entries.size > this.limit) this.entries.delete(this.entries.keys().next().value!)
  }

  delete(key: string) {
    return this.entries.delete(key)
  }
}

export class ByteLruCache<V extends { size: number; expiresAt: number }> {
  private entries = new Map<string, V>()
  private totalBytes = 0

  constructor(private maxBytes: number, private maxEntries = Infinity) {}

  get(key: string): V | undefined {
    const entry = this.entries.get(key)
    if (!entry) return undefined
    this.entries.delete(key)
    if (entry.expiresAt <= Date.now()) {
      this.totalBytes -= entry.size
      return undefined
    }
    this.entries.set(key, entry)
    return entry
  }

  set(key: string, entry: V) {
    const previous = this.entries.get(key)
    if (previous) {
      this.entries.delete(key)
      this.totalBytes -= previous.size
    }
    this.entries.set(key, entry)
    this.totalBytes += entry.size
    this.evict()
  }

  grow(key: string, entry: V, delta: number) {
    if (this.entries.get(key) !== entry) return
    entry.size += delta
    this.totalBytes += delta
    this.evict()
  }

  private evict() {
    const now = Date.now()
    for (const [key, entry] of this.entries) {
      if (entry.expiresAt <= now || this.totalBytes > this.maxBytes || this.entries.size > this.maxEntries) {
        this.entries.delete(key)
        this.totalBytes -= entry.size
      } else {
        break
      }
    }
  }
}
