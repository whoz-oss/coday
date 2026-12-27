import { Injectable } from '@angular/core'
import { ReasoningEffort } from '@whoz-oss/agentos-api-client'

/** localStorage key prefix of the model and effort chosen in the composer of the cases (#2142). */
export const COMPOSER_SETTINGS_KEY_PREFIX = 'agentos.composer-settings.'

/**
 * What the user chose in the composer for the next agent turn: an AI model (alias or API name) and a reasoning effort,
 * each null when not chosen (the agent's own, or the case default, then applies).
 */
export interface ComposerSettings {
  modelName: string | null
  reasoningEffort: ReasoningEffort | null
}

/**
 * The choice as it travels with a message: only the fields that were chosen. Local type on purpose: it is intersected
 * with the generated request where a body is typed, so it does not depend on the regenerated client.
 */
export interface MessageSettings {
  modelName?: string
  reasoningEffort?: ReasoningEffort
}

/** The fields of [settings] that carry a choice, ready to be spread in the body of a message. */
export function toMessageSettings(settings: Partial<ComposerSettings> | null | undefined): MessageSettings {
  return {
    ...(settings?.modelName ? { modelName: settings.modelName } : {}),
    ...(settings?.reasoningEffort ? { reasoningEffort: settings.reasoningEffort } : {}),
  }
}

/**
 * ComposerSettingsService — keeps the model and effort chosen in a case's composer, per case, across case switches,
 * reloads and restarts (#2142). The choice belongs to the person who made it and travels with each message that
 * starts an agent turn: it is never saved on the case. Storage failures (private mode, quota) and unreadable values
 * are ignored: the choice then lives only as long as the composer.
 */
@Injectable({ providedIn: 'root' })
export class ComposerSettingsService {
  /** The choice stored for [caseId], or null when there is none. */
  load(caseId: string | null | undefined): ComposerSettings | null {
    if (!caseId) return null
    try {
      const raw = localStorage.getItem(COMPOSER_SETTINGS_KEY_PREFIX + caseId)
      if (!raw) return null
      const parsed: unknown = JSON.parse(raw)
      if (!parsed || typeof parsed !== 'object') return null
      const { modelName, reasoningEffort } = parsed as Record<string, unknown>
      const model = typeof modelName === 'string' && modelName.trim() ? modelName : null
      const effort =
        typeof reasoningEffort === 'string' && Object.values<string>(ReasoningEffort).includes(reasoningEffort)
          ? (reasoningEffort as ReasoningEffort)
          : null
      return model || effort ? { modelName: model, reasoningEffort: effort } : null
    } catch {
      return null
    }
  }

  /** Stores [settings] as the choice of [caseId]; a choice with neither field removes it. */
  save(caseId: string | null | undefined, settings: ComposerSettings): void {
    if (!caseId) return
    if (!settings.modelName && !settings.reasoningEffort) {
      this.clear(caseId)
      return
    }
    try {
      localStorage.setItem(COMPOSER_SETTINGS_KEY_PREFIX + caseId, JSON.stringify(settings))
    } catch {
      // localStorage may be unavailable (e.g. private mode); the choice then lives only in the composer.
    }
  }

  /** Removes the choice of [caseId]. */
  clear(caseId: string | null | undefined): void {
    if (!caseId) return
    try {
      localStorage.removeItem(COMPOSER_SETTINGS_KEY_PREFIX + caseId)
    } catch {
      // Nothing to remove when the storage is unavailable.
    }
  }
}
