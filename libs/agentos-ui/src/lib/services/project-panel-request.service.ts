import { Injectable, signal } from '@angular/core'

/** The side panels of the project page that a menu of the tree can open. */
export type ProjectPanel = 'members' | 'files'

/**
 * The panel of a project that the sidenav tree asked the project page to open (#2160).
 *
 * Root service, a one-signal handoff: the shell records the request when the user picks Members or Files in the menu of a
 * project row, then navigates to the project page; the page opens the panel once it shows that project, and clears the
 * request. It is a signal and not a query parameter so that it works when the page is already shown (no navigation
 * happens) and leaves nothing in the URL that would reopen the panel on a reload.
 */
@Injectable({ providedIn: 'root' })
export class ProjectPanelRequestService {
  private readonly _pending = signal<{ projectId: string; panel: ProjectPanel } | null>(null)
  readonly pending = this._pending.asReadonly()

  request(projectId: string, panel: ProjectPanel): void {
    this._pending.set({ projectId, panel })
  }

  clear(): void {
    this._pending.set(null)
  }
}
