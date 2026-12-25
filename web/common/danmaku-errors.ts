import selectionRules from '../../shared/danmaku-selection.json' with { type: 'json' }
import { HttpStatusError } from './http.ts'

export type DanmakuErrorKind = keyof typeof selectionRules.errors

export const danmakuErrorMessage = (kind: DanmakuErrorKind): string => selectionRules.errors[kind]

export class DanmakuServiceError extends Error {
  constructor(message: string) {
    super(message)
    this.name = 'DanmakuServiceError'
  }
}

function isServicePayloadError(error: unknown): boolean {
  return error instanceof SyntaxError || (
    error instanceof Error && (
      error.name === 'DanmakuServiceError' ||
      error.message === '响应过大' ||
      error.message === '响应为空'
    )
  )
}

export function classifyDanmakuError(error: unknown, callerSignal?: AbortSignal): DanmakuErrorKind {
  if (error instanceof HttpStatusError) {
    if (error.errorKind && error.errorKind in selectionRules.errors) {
      return error.errorKind as DanmakuErrorKind
    }
    if (error.status === 401 || error.status === 403 || error.status === 429) return 'restricted'
    if (error.status === 408 || error.status === 504) return 'timeout'
    return 'service'
  }
  if (error instanceof DOMException) {
    if (error.name === 'TimeoutError') return 'timeout'
    if (error.name === 'AbortError' && !callerSignal?.aborted) return 'timeout'
  }
  if (isServicePayloadError(error)) return 'service'
  return 'unreachable'
}

export function isTransientDanmakuError(error: unknown, callerSignal?: AbortSignal): boolean {
  if (callerSignal?.aborted) return false
  if (error instanceof HttpStatusError) {
    if (error.retryable) return true
    if (error.errorKind) return error.errorKind === 'timeout' || error.errorKind === 'unreachable'
    return error.status === 408 || error.status >= 500
  }
  if (error instanceof SyntaxError || (error instanceof Error && error.name === 'DanmakuServiceError')) return false
  const kind = classifyDanmakuError(error, callerSignal)
  return kind === 'timeout' || kind === 'unreachable'
}

export function classifyDanmakuUpstream(error: unknown) {
  const kind = classifyDanmakuError(error)
  const retryable = error instanceof HttpStatusError
    ? error.status === 408 || error.status >= 500
    : kind === 'timeout' || kind === 'unreachable'
  const status = kind === 'restricted'
    ? (error instanceof HttpStatusError ? error.status : 429)
    : kind === 'timeout' ? 504 : 502
  const message = kind === 'restricted'
    ? 'Danmaku upstream restricted'
    : kind === 'timeout'
      ? 'Danmaku upstream timeout'
      : kind === 'service'
        ? 'Danmaku upstream error'
        : 'Upstream metadata unavailable'
  const reason = error instanceof HttpStatusError
    ? `HTTP ${error.status}`
    : error instanceof Error ? error.name : 'Error'
  return { status, kind, message, reason, retryable }
}
