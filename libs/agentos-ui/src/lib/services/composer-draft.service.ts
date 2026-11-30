import { Injectable } from '@angular/core'

/** localStorage key prefix of the reply drafts of the cases (#1812). */
export const COMPOSER_DRAFT_KEY_PREFIX = 'agentos.composer-draft.'

/**
 * ComposerDraftService — keeps what the user typed in a case's reply composer and has not sent, per case, across
 * case switches, reloads and restarts (#1812). A blank text is never stored. Storage failures (private mode, quota)
 * are ignored: the draft then lives only as long as the composer.
 */
@Injectable({ providedIn: 'root' })
export class ComposerDraftService {
  /** The draft of [caseId], or '' when there is none. */
  load(caseId: string | null | undefined): string {
    if (!caseId) return ''
    try {
      return localStorage.getItem(COMPOSER_DRAFT_KEY_PREFIX + caseId) ?? ''
    } catch {
      return ''
    }
  }

  /** Stores [text] as the draft of [caseId]; a blank text removes it. */
  save(caseId: string | null | undefined, text: string): void {
    if (!caseId) return
    if (!text.trim()) {
      this.clear(caseId)
      return
    }
    try {
      localStorage.setItem(COMPOSER_DRAFT_KEY_PREFIX + caseId, text)
    } catch {
      // localStorage may be unavailable (e.g. private mode); the draft then lives only in the composer.
    }
  }

  /** Removes the draft of [caseId] (its message was sent). */
  clear(caseId: string | null | undefined): void {
    if (!caseId) return
    try {
      localStorage.removeItem(COMPOSER_DRAFT_KEY_PREFIX + caseId)
    } catch {
      // Nothing to remove when the storage is unavailable.
    }
  }
}
