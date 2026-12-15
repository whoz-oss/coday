import { ChangeDetectionStrategy, Component, computed, inject, signal } from '@angular/core'
import { FormsModule } from '@angular/forms'
import { MatButtonModule } from '@angular/material/button'
import { MatDialog } from '@angular/material/dialog'
import { MatIconModule } from '@angular/material/icon'
import { MatProgressSpinnerModule } from '@angular/material/progress-spinner'
import { firstValueFrom } from 'rxjs'
import {
  FactoryApiError,
  GitHubKey,
  GitHubKeyTransferConflict,
  GitHubKeyWorkstream,
} from '../../../core/factory-api.service'
import { GitHubKeysStateService } from '../../../core/github-keys-state.service'
import { ConfirmDialogComponent, ConfirmDialogData } from '../confirm-dialog.component'

/** Pill of the last verification of a key: label, icon and tone (a CSS modifier). */
const STATUS_PILLS: Record<GitHubKey['status'], { label: string; icon: string }> = {
  connected: { label: 'Connected', icon: 'check_circle' },
  invalid: { label: 'Invalid token', icon: 'error' },
  unreachable: { label: 'Not verified', icon: 'warning' },
}

const TRANSFER_REQUIRED = 'GITHUB_KEY_TRANSFER_REQUIRED'

const NO_KEY_CONSEQUENCE = 'They will have no GitHub key: their PR checks will fail until a key is assigned.'

type KeyForm = { kind: 'create' } | { kind: 'edit'; keyId: string }

interface Feedback {
  tone: 'success' | 'error' | 'warn'
  text: string
}

function apiMessage(error: FactoryApiError, fallback: string): string {
  return `${error.message?.trim() || fallback} (${error.code})`
}

function sameSet(a: readonly string[], b: readonly string[]): boolean {
  return a.length === b.length && a.every((value) => b.includes(value))
}

function readConflicts(error: FactoryApiError): GitHubKeyTransferConflict[] {
  const raw = error.details?.['conflicts']
  return Array.isArray(raw) ? (raw as GitHubKeyTransferConflict[]) : []
}

function plural(count: number, noun: string): string {
  return `${count} ${noun}${count === 1 ? '' : 's'}`
}

/**
 * Named GitHub keys of the organization, assigned to workstreams, used by the deterministic PR checks step.
 *
 * A key holds one token, verified against GitHub when saved and never shown back (only a masked hint). A key may serve
 * several workstreams; a workstream has at most one key. There is no global fallback: a workstream without a key has its
 * PR checks refused. Taking a workstream from another key is a transfer the server only accepts once explicitly
 * confirmed, and removing workstreams from a key or deleting it is confirmed first, listing the workstreams impacted.
 */
@Component({
  selector: 'sf-github-keys-panel',
  imports: [FormsModule, MatButtonModule, MatIconModule, MatProgressSpinnerModule],
  templateUrl: './github-keys-panel.component.html',
  styleUrl: './github-keys-panel.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
  providers: [GitHubKeysStateService],
})
export class GitHubKeysPanelComponent {
  private readonly state = inject(GitHubKeysStateService)
  private readonly dialog = inject(MatDialog)

  protected readonly busy = this.state.saving
  protected readonly loading = this.state.loading

  protected readonly loadError = computed(() =>
    this.state.error() && !this.state.overview()
      ? this.state.error()?.message?.trim() || 'Unable to load the GitHub keys.'
      : null
  )

  /** Keys sorted as the server sent them, each with the names of its workstreams. */
  protected readonly rows = computed(() => {
    const overview = this.state.overview()
    if (!overview) return []
    const names = new Map(overview.workstreams.map((workstream) => [workstream.workstreamId, workstream.name]))
    return overview.keys.map((key) => ({
      key,
      pill: STATUS_PILLS[key.status],
      login: key.login ? `@${key.login}` : null,
      workstreamNames: key.workstreamIds.map((id) => names.get(id) ?? id),
    }))
  })

  /** Live workstreams that no key serves: their PR checks are refused. */
  protected readonly keyless = computed<GitHubKeyWorkstream[]>(() =>
    (this.state.overview()?.workstreams ?? []).filter(
      (workstream) => workstream.githubKeyId === null && workstream.status !== 'archived'
    )
  )

  private readonly keyNames = computed(
    () => new Map((this.state.overview()?.keys ?? []).map((key) => [key.keyId, key.name]))
  )

  // ───────────── Add / edit form ─────────────

  protected readonly form = signal<KeyForm | null>(null)
  protected readonly formName = signal('')
  /** What the administrator typed; never prefilled, sent only by the save call and cleared once stored. */
  protected readonly formToken = signal('')
  protected readonly tokenVisible = signal(false)
  protected readonly selectedWorkstreamIds = signal<string[]>([])
  protected readonly formError = signal<string | null>(null)

  /** Result of the last test / delete / save: a banner under the table. */
  protected readonly feedback = signal<Feedback | null>(null)

  protected readonly editedKey = computed(() => {
    const form = this.form()
    return form?.kind === 'edit' ? (this.state.overview()?.keys.find((key) => key.keyId === form.keyId) ?? null) : null
  })

  /** Workstreams offered in the form: the live ones, plus any archived one the key already holds. */
  protected readonly selectableWorkstreams = computed(() => {
    const held = this.editedKey()?.workstreamIds ?? []
    return (this.state.overview()?.workstreams ?? []).filter(
      (workstream) => workstream.status !== 'archived' || held.includes(workstream.workstreamId)
    )
  })

  protected readonly canSubmit = computed(() => {
    const form = this.form()
    if (!form || this.busy()) return false
    if (!this.formName().trim()) return false
    if (form.kind === 'create') return this.formToken().trim().length > 0
    const key = this.editedKey()
    if (!key) return false
    return (
      this.formName().trim() !== key.name ||
      this.formToken().trim().length > 0 ||
      !sameSet(this.selectedWorkstreamIds(), key.workstreamIds)
    )
  })

  constructor() {
    this.state.load()
  }

  protected reload(): void {
    this.feedback.set(null)
    this.state.load()
  }

  protected openCreate(): void {
    this.feedback.set(null)
    this.resetForm({ kind: 'create' }, '', [])
  }

  protected openEdit(key: GitHubKey): void {
    this.feedback.set(null)
    this.resetForm({ kind: 'edit', keyId: key.keyId }, key.name, key.workstreamIds)
  }

  protected closeForm(): void {
    this.form.set(null)
    this.formName.set('')
    this.formToken.set('')
    this.tokenVisible.set(false)
    this.selectedWorkstreamIds.set([])
    this.formError.set(null)
  }

  protected onNameChange(value: string): void {
    this.formError.set(null)
    this.formName.set(value ?? '')
  }

  protected onTokenChange(value: string): void {
    this.formError.set(null)
    this.formToken.set(value ?? '')
  }

  protected toggleTokenVisibility(): void {
    this.tokenVisible.update((visible) => !visible)
  }

  protected toggleWorkstream(workstreamId: string, selected: boolean): void {
    this.formError.set(null)
    this.selectedWorkstreamIds.update((ids) => {
      const without = ids.filter((id) => id !== workstreamId)
      return selected ? [...without, workstreamId] : without
    })
  }

  /** What the key currently used by a workstream is, for the form: none, this key, or another key (a transfer). */
  protected workstreamHint(workstream: GitHubKeyWorkstream): string {
    if (workstream.githubKeyId === null) return 'no key'
    const form = this.form()
    if (form?.kind === 'edit' && workstream.githubKeyId === form.keyId) return 'this key'
    return `uses “${this.keyNames().get(workstream.githubKeyId) ?? workstream.githubKeyId}” — transfer`
  }

  /**
   * Creates or updates the key, then sets its workstreams. A new key is created first and the form then switches to
   * edit mode, so a failure on a later step never makes a retry create the key twice.
   */
  protected async submit(): Promise<void> {
    const form = this.form()
    if (!form || !this.canSubmit()) return
    this.formError.set(null)
    this.feedback.set(null)
    const name = this.formName().trim()
    const token = this.formToken().trim()
    const selected = this.selectedWorkstreamIds()
    let saved: GitHubKey | null = null
    try {
      let keyId: string
      if (form.kind === 'create') {
        saved = await firstValueFrom(this.state.create(name, token))
        keyId = saved.keyId
        this.form.set({ kind: 'edit', keyId })
        this.afterTokenStored()
      } else {
        keyId = form.keyId
        const current = this.editedKey()
        const removed = (current?.workstreamIds ?? []).filter((id) => !selected.includes(id))
        if (removed.length > 0 && !(await this.confirmUnassign(current?.name ?? name, removed))) return
        const changes: { name?: string; token?: string } = {}
        if (current && name !== current.name) changes.name = name
        if (token) changes.token = token
        if (Object.keys(changes).length > 0) {
          saved = await firstValueFrom(this.state.update(keyId, changes))
          if (changes.token) this.afterTokenStored()
        }
      }
      const held = this.state.overview()?.keys.find((key) => key.keyId === keyId)?.workstreamIds ?? []
      if (!sameSet(selected, held) && !(await this.assign(keyId, name, selected))) {
        this.formError.set('Transfer cancelled — the workstreams of this key were not changed.')
        return
      }
    } catch (error) {
      this.formError.set(apiMessage(error as FactoryApiError, 'Unable to save the GitHub key.'))
      return
    }
    this.closeForm()
    this.feedback.set(
      saved?.status === 'unreachable'
        ? {
            tone: 'warn',
            text: `GitHub key “${name}” saved, but GitHub could not be reached to verify it. Test it again later.`,
          }
        : { tone: 'success', text: `GitHub key “${name}” saved.` }
    )
  }

  protected test(key: GitHubKey): void {
    if (this.busy()) return
    this.feedback.set(null)
    this.state.test(key.keyId).subscribe({
      next: (result) =>
        this.feedback.set(
          result.status === 'connected'
            ? {
                tone: 'success',
                text: `“${result.name}” is connected${result.login ? ` as @${result.login}` : ''}.`,
              }
            : {
                tone: result.status === 'invalid' ? 'error' : 'warn',
                text: `“${result.name}”: ${result.message?.trim() || (result.status === 'invalid' ? 'GitHub rejected this token.' : 'GitHub could not be reached.')}`,
              }
        ),
      error: (error: FactoryApiError) =>
        this.feedback.set({ tone: 'error', text: apiMessage(error, 'Unable to test the key.') }),
    })
  }

  /** Deletes the key after a confirmation that lists the workstreams left without a key. */
  protected async remove(key: GitHubKey): Promise<void> {
    if (this.busy()) return
    const impacted = this.workstreamNames(key.workstreamIds)
    const confirmed = await this.confirm({
      title: `Delete GitHub key “${key.name}”?`,
      message:
        impacted.length === 0
          ? 'No workstream uses this key.'
          : `${plural(impacted.length, 'workstream')} will lose this key. ${NO_KEY_CONSEQUENCE}`,
      detail: impacted.length > 0 ? impacted.join(', ') : undefined,
      confirmLabel: 'Delete',
      destructive: true,
    })
    if (!confirmed) return
    this.feedback.set(null)
    this.state.remove(key.keyId).subscribe({
      next: (result) => {
        if (this.isEditing(key.keyId)) this.closeForm()
        this.feedback.set({
          tone: 'success',
          text:
            result.unassignedWorkstreamIds.length > 0
              ? `GitHub key “${key.name}” deleted. ${plural(result.unassignedWorkstreamIds.length, 'workstream')} left without a key.`
              : `GitHub key “${key.name}” deleted.`,
        })
      },
      error: (error: FactoryApiError) =>
        this.feedback.set({ tone: 'error', text: apiMessage(error, 'Unable to delete the key.') }),
    })
  }

  /**
   * Sets the workstreams of the key. A workstream held by another key makes the server answer 409
   * `GITHUB_KEY_TRANSFER_REQUIRED` without writing anything; the request is then resent with `transfer: true` only
   * once the administrator confirmed. Resolves false when the transfer is declined.
   */
  private async assign(keyId: string, keyName: string, workstreamIds: string[]): Promise<boolean> {
    try {
      await firstValueFrom(this.state.assign(keyId, workstreamIds, false))
      return true
    } catch (error) {
      const failure = error as FactoryApiError
      if (failure.code !== TRANSFER_REQUIRED) throw failure
      const conflicts = readConflicts(failure)
      const sources = [...new Set(conflicts.map((conflict) => conflict.currentKeyName))]
      const confirmed = await this.confirm({
        title: `Transfer ${plural(conflicts.length, 'workstream')} from ${
          sources.length === 1 ? `“${sources[0]}”` : 'other keys'
        } to “${keyName}”?`,
        message: `These workstreams already use another GitHub key. They will use “${keyName}” instead and the other key loses them.`,
        detail: conflicts.map((conflict) => `${conflict.workstreamName} (from ${conflict.currentKeyName})`).join(', '),
        confirmLabel: 'Transfer',
      })
      if (!confirmed) return false
      await firstValueFrom(this.state.assign(keyId, workstreamIds, true))
      return true
    }
  }

  private confirmUnassign(keyName: string, workstreamIds: string[]): Promise<boolean> {
    const names = this.workstreamNames(workstreamIds)
    return this.confirm({
      title: `Remove ${plural(names.length, 'workstream')} from “${keyName}”?`,
      message: NO_KEY_CONSEQUENCE,
      detail: names.join(', '),
      confirmLabel: 'Remove',
      destructive: true,
    })
  }

  private confirm(data: ConfirmDialogData): Promise<boolean> {
    return firstValueFrom(
      this.dialog
        .open<ConfirmDialogComponent, ConfirmDialogData, boolean>(ConfirmDialogComponent, {
          data,
          width: '480px',
        })
        .afterClosed()
    ).then((result) => result === true)
  }

  private workstreamNames(workstreamIds: string[]): string[] {
    const names = new Map(
      (this.state.overview()?.workstreams ?? []).map((workstream) => [workstream.workstreamId, workstream.name])
    )
    return workstreamIds.map((id) => names.get(id) ?? id)
  }

  private isEditing(keyId: string): boolean {
    const form = this.form()
    return form?.kind === 'edit' && form.keyId === keyId
  }

  private afterTokenStored(): void {
    this.formToken.set('')
    this.tokenVisible.set(false)
  }

  private resetForm(form: KeyForm, name: string, workstreamIds: string[]): void {
    this.form.set(form)
    this.formName.set(name)
    this.formToken.set('')
    this.tokenVisible.set(false)
    this.selectedWorkstreamIds.set([...workstreamIds])
    this.formError.set(null)
  }
}
