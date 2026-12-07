import { Injectable, signal } from '@angular/core'
import { sameModel } from '../components/composer-autocomplete/model-command'

/** localStorage key of the models the user validated recently, per device (#1973). */
export const RECENT_MODELS_KEY = 'agentos.recent-models'

/** How many recent models the popover shows. */
export const RECENT_MODELS_SHOWN = 3

/** One more than shown, so that [RECENT_MODELS_SHOWN] remain once the model in use is left out. */
const RECENT_MODELS_STORED = RECENT_MODELS_SHOWN + 1

/**
 * RecentModelsService — remembers the models a user validated in the model popover or in the `/model` picker, most
 * recent first, in the browser (`localStorage`). Storage failures (private mode, quota) are ignored: the list then
 * lives as long as the page.
 */
@Injectable({ providedIn: 'root' })
export class RecentModelsService {
  private readonly _recent = signal<string[]>(this.readStored())

  /** The names stored, most recent first. */
  readonly recent = this._recent.asReadonly()

  /**
   * Records a validated model: moved to the front, once (compared case-insensitively, the latest spelling wins),
   * the oldest ones dropped. "Default" (null or blank) is never recorded.
   */
  record(model: string | null | undefined): void {
    const name = model?.trim()
    if (!name) return
    const next = [name, ...this._recent().filter((known) => !sameModel(known, name))].slice(0, RECENT_MODELS_STORED)
    this._recent.set(next)
    try {
      localStorage.setItem(RECENT_MODELS_KEY, JSON.stringify(next))
    } catch {
      // localStorage may be unavailable (e.g. private mode); the list then lives as long as the page.
    }
  }

  private readStored(): string[] {
    try {
      const parsed: unknown = JSON.parse(localStorage.getItem(RECENT_MODELS_KEY) ?? '[]')
      if (!Array.isArray(parsed)) return []
      return parsed
        .filter((entry): entry is string => typeof entry === 'string' && entry.trim().length > 0)
        .slice(0, RECENT_MODELS_STORED)
    } catch {
      return []
    }
  }
}
