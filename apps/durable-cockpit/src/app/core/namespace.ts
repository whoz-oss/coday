import { Injectable, signal } from '@angular/core'

const KEY = 'durable.namespaceId'

/**
 * The AgentOS namespace last used in the cockpit (Connections, new watch), remembered in this browser
 * only: a convenience, the watch itself stores its namespace.
 */
@Injectable({ providedIn: 'root' })
export class NamespaceStore {
  readonly namespaceId = signal(read())

  set(value: string): void {
    const trimmed = value.trim()
    this.namespaceId.set(trimmed)
    try {
      localStorage.setItem(KEY, trimmed)
    } catch {
      // Storage unavailable (private window): kept for this page only.
    }
  }
}

function read(): string {
  try {
    return localStorage.getItem(KEY) ?? ''
  } catch {
    return ''
  }
}
