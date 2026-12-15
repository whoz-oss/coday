import { Injectable, signal } from '@angular/core'

/** localStorage key of the "show every namespace" choice, shared by the menu, the sections and the rail badges. */
export const NAMESPACE_SHOW_ALL_STORAGE_KEY = 'agentos.sidebar.namespaces.showAll'

/**
 * Whether the namespace lists are expanded (every namespace) or collapsed (personal, starred and open ones, when there
 * are more namespaces than the threshold). One state for every place that lists namespaces, persisted across sessions.
 */
@Injectable({ providedIn: 'root' })
export class NamespaceVisibilityStateService {
  private readonly _showAll = signal(this.readStored())
  readonly showAll = this._showAll.asReadonly()

  setShowAll(value: boolean): void {
    this._showAll.set(value)
    try {
      localStorage.setItem(NAMESPACE_SHOW_ALL_STORAGE_KEY, String(value))
    } catch {
      // localStorage may be unavailable (e.g. private mode); the choice still applies for the session.
    }
  }

  toggleShowAll(): void {
    this.setShowAll(!this._showAll())
  }

  private readStored(): boolean {
    try {
      return localStorage.getItem(NAMESPACE_SHOW_ALL_STORAGE_KEY) === 'true'
    } catch {
      return false
    }
  }
}
