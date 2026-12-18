import { DestroyRef, inject, Injectable, InjectionToken, isDevMode, computed, signal } from '@angular/core'
import { DOCUMENT } from '@angular/common'

/** What `GET /version.json` answers: the client build served by this Coday. */
export interface AppVersion {
  /** Package version, the one shown to the user. */
  version: string
  /** Version + commit (or timestamp): the only value compared, so two deployments of one release differ. */
  build: string
}

/** The version check runs outside dev mode only, like the service worker. Overridden in tests (Jest is in dev mode). */
export const APP_VERSION_CHECK_ENABLED = new InjectionToken<boolean>('APP_VERSION_CHECK_ENABLED', {
  providedIn: 'root',
  factory: () => !isDevMode(),
})

/** How often a visible or hidden page rechecks the deployed build. */
export const APP_VERSION_CHECK_INTERVAL_MS = 10 * 60 * 1000

const VERSION_URL = '/version.json'

/**
 * AppVersionService — tells whether a newer Coday build than the one this page runs has been deployed.
 *
 * The first successful read of `version.json` is the running build; later reads (when the tab becomes visible again and
 * every 10 minutes) are compared to it on `build`. A failed or malformed read is silent: the next check retries.
 * Known limit: if the very first read fails and a later one succeeds after a deployment, that deployment is taken as the
 * running build; the next one is detected.
 *
 * The service never reloads by itself: [reload] is called by a user action only.
 */
@Injectable({ providedIn: 'root' })
export class AppVersionService {
  private readonly enabled = inject(APP_VERSION_CHECK_ENABLED)
  private readonly document = inject(DOCUMENT)
  private readonly destroyRef = inject(DestroyRef)

  readonly running = signal<AppVersion | null>(null)
  readonly latest = signal<AppVersion | null>(null)
  readonly updateAvailable = computed(() => {
    const running = this.running()
    const latest = this.latest()
    return !!running && !!latest && running.build !== latest.build
  })

  private started = false
  private checking = false

  /** Idempotent: every badge and the application initializer call it, the first call wires the checks. */
  start(): void {
    const view = this.document.defaultView
    if (this.started || !this.enabled || !view) return
    this.started = true

    void this.check()
    const interval = view.setInterval(() => void this.check(), APP_VERSION_CHECK_INTERVAL_MS)
    const onVisibilityChange = (): void => {
      if (this.document.visibilityState === 'visible') void this.check()
    }
    this.document.addEventListener('visibilitychange', onVisibilityChange)
    this.destroyRef.onDestroy(() => {
      view.clearInterval(interval)
      this.document.removeEventListener('visibilitychange', onVisibilityChange)
    })
  }

  /** Reads `version.json` once. Never throws; a check already in flight makes this one a no-op. */
  async check(): Promise<void> {
    if (this.checking) return
    this.checking = true
    try {
      const response = await fetch(VERSION_URL, { cache: 'no-store' })
      if (!response.ok) return
      const body: unknown = await response.json()
      if (!isAppVersion(body)) return
      const read: AppVersion = { version: body.version, build: body.build }
      if (this.running() === null) this.running.set(read)
      else this.latest.set(read)
    } catch {
      // Silent: offline, or no version.json (e.g. a build older than this feature). The next check retries.
    } finally {
      this.checking = false
    }
  }

  /**
   * Plain page reload: the `beforeunload` confirmation of UnsentDraftService applies, drafts are kept.
   * Only a user action calls it.
   */
  reload(): void {
    this.document.defaultView?.location.reload()
  }
}

function isAppVersion(value: unknown): value is AppVersion {
  if (typeof value !== 'object' || value === null) return false
  const { version, build } = value as Record<string, unknown>
  return typeof version === 'string' && !!version && typeof build === 'string' && !!build
}
