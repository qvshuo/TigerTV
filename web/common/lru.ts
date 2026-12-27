export class LruCache<V> {
  private entries = new Map<string, { value: V; expiresAt?: number }>()

  constructor(private limit: number, private ttlMs?: number) {}

  private expired(expiresAt: number | undefined, now: number) {
    return expiresAt !== undefined && (expiresAt <= now || (this.ttlMs !== undefined && expiresAt - now > this.ttlMs))
  }

  get(key: string): V | undefined {
    const entry = this.entries.get(key)
    if (!entry) return undefined
    this.entries.delete(key)
    if (this.expired(entry.expiresAt, Date.now())) return undefined
    this.entries.set(key, entry)
    return entry.value
  }

  set(key: string, value: V, expiresAt = this.ttlMs !== undefined ? Date.now() + this.ttlMs : undefined) {
    const now = Date.now()
    if (this.expired(expiresAt, now)) return
    this.entries.delete(key)
    this.entries.set(key, { value, expiresAt })
    if (this.entries.size <= this.limit) return
    for (const [key, entry] of this.entries) {
      if (this.expired(entry.expiresAt, now)) this.entries.delete(key)
    }
    if (this.entries.size > this.limit) this.entries.delete(this.entries.keys().next().value!)
  }

  delete(key: string) {
    return this.entries.delete(key)
  }
}

export class WeightedLruCache<V extends { size: number; expiresAt: number }> {
  private entries = new Map<string, V>()
  private totalSize = 0
  private earliestExpiry = Infinity

  constructor(private maxSize: number, private maxEntries = Infinity) {}

  get(key: string): V | undefined {
    const entry = this.entries.get(key)
    if (!entry) return undefined
    this.entries.delete(key)
    if (entry.expiresAt <= Date.now()) {
      this.totalSize -= entry.size
      return undefined
    }
    this.entries.set(key, entry)
    return entry
  }

  set(key: string, entry: V) {
    if (entry.size > this.maxSize || entry.expiresAt <= Date.now()) return
    const previous = this.entries.get(key)
    if (previous) {
      this.entries.delete(key)
      this.totalSize -= previous.size
    }
    this.entries.set(key, entry)
    this.earliestExpiry = Math.min(this.earliestExpiry, entry.expiresAt)
    this.totalSize += entry.size
    this.evict()
  }

  grow(key: string, entry: V, delta: number) {
    if (this.entries.get(key) !== entry) return
    if (entry.size + delta > this.maxSize) {
      this.entries.delete(key)
      this.totalSize -= entry.size
      return
    }
    entry.size += delta
    this.totalSize += delta
    this.evict()
  }

  private evict() {
    if (this.totalSize <= this.maxSize && this.entries.size <= this.maxEntries) return
    const now = Date.now()
    if (this.earliestExpiry <= now) {
      this.earliestExpiry = Infinity
      for (const [key, entry] of this.entries) {
        if (entry.expiresAt <= now) {
          this.entries.delete(key)
          this.totalSize -= entry.size
        } else {
          this.earliestExpiry = Math.min(this.earliestExpiry, entry.expiresAt)
        }
      }
    }
    for (const [key, entry] of this.entries) {
      if (this.totalSize <= this.maxSize && this.entries.size <= this.maxEntries) break
      this.entries.delete(key)
      this.totalSize -= entry.size
    }
  }
}
