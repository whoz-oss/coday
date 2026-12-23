import { computed, DestroyRef, inject, Injectable, signal } from '@angular/core'
import { takeUntilDestroyed } from '@angular/core/rxjs-interop'
import { VersionControllerService } from '@whoz-oss/agentos-api-client'

/** What the interface says when the release version cannot be known. */
export const VERSION_UNKNOWN_LABEL = 'version unknown'

interface ResolvedVersion {
  label: string
  fullVersion: string | null
}

/** The leading `major.minor.patch` of a version, e.g. `3.52.0` from `3.52.0` or `0.0.0-workstream-forge.12`. */
const LEADING_RELEASE = /^(\d+)\.(\d+)\.(\d+)/

const UNKNOWN: ResolvedVersion = { label: VERSION_UNKNOWN_LABEL, fullVersion: null }

/**
 * Release version of the running AgentOS (`GET /api/version`), for the sidebar.
 *
 * The value is read once per page load: a reload after a deployment reads the new release (the endpoint answers
 * `no-cache`), and nothing polls. The label is the short form `v<major>.<minor>.<patch>`; the raw version, which tells a
 * workstream prerelease (`0.0.0-workstream-<slug>.<n>`) apart, is kept for the tooltip.
 *
 * The version is information, not a feature: any failure (an older AgentOS answering 404, a network error, a blank
 * value, a version without a leading `X.Y.Z`) ends as `version unknown`, with no toast, no error state and no retry.
 */
@Injectable({ providedIn: 'root' })
export class AppVersionStateService {
  private readonly api = inject(VersionControllerService)
  private readonly destroyRef = inject(DestroyRef)
  private readonly resolved = signal<ResolvedVersion | null>(null)
  private requested = false

  /** `null` until the answer, then `v<major>.<minor>.<patch>` or `version unknown`. */
  readonly label = computed(() => this.resolved()?.label ?? null)
  /** The version exactly as AgentOS returned it, for the tooltip; `null` when there is none. */
  readonly fullVersion = computed(() => this.resolved()?.fullVersion ?? null)

  /** Asks AgentOS for its version. Idempotent: only the first call sends a request. */
  load(): void {
    if (this.requested) return
    this.requested = true
    try {
      this.api
        .getVersion()
        .pipe(takeUntilDestroyed(this.destroyRef))
        .subscribe({
          next: (response) => this.resolved.set(resolve(response?.version)),
          error: () => this.resolved.set(UNKNOWN),
        })
    } catch {
      this.resolved.set(UNKNOWN)
    }
  }
}

function resolve(version: string | null | undefined): ResolvedVersion {
  if (typeof version !== 'string' || version.trim() === '') return UNKNOWN
  const raw = version.trim()
  const release = LEADING_RELEASE.exec(raw)
  if (!release) return { label: VERSION_UNKNOWN_LABEL, fullVersion: raw }
  return { label: `v${release[1]}.${release[2]}.${release[3]}`, fullVersion: raw }
}
