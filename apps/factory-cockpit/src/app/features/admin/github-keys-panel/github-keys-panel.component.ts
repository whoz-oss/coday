import { ChangeDetectionStrategy, Component, computed, inject, signal } from '@angular/core'
import { FormsModule } from '@angular/forms'
import { MatDialog } from '@angular/material/dialog'
import { MatIconModule } from '@angular/material/icon'
import {
  ButtonDirective,
  CheckDirective,
  ControlDirective,
  DsStatusTone,
  dsDialogSize,
  EmptyStateComponent,
  FieldsetComponent,
  FormFieldComponent,
  IconButtonDirective,
  NoticeComponent,
  NoticeTone,
  SpinnerComponent,
  StatusComponent,
  SurfaceDirective,
} from '@whoz-oss/design-system'
import { firstValueFrom } from 'rxjs'
import {
  FactoryApiError,
  GitHubKey,
  GitHubKeyTransferConflict,
  GitHubKeyWorkstream,
} from '../../../core/factory-api.service'
import { GitHubKeysStateService } from '../../../core/github-keys-state.service'
import { ConfirmDialogComponent, ConfirmDialogData } from '../confirm-dialog.component'

/** Pill of the last verification of a key: label, icon and `ds-status` tone. */
export const STATUS_PILLS: Record<GitHubKey['status'], { label: string; icon: string; tone: DsStatusTone }> = {
  connected: { label: 'Connected', icon: 'check_circle', tone: 'success' },
  invalid: { label: 'Invalid token', icon: 'error', tone: 'failed' },
  unreachable: { label: 'Not verified', icon: 'warning', tone: 'waiting' },
}

const TRANSFER_REQUIRED = 'GITHUB_KEY_TRANSFER_REQUIRED'

const NO_KEY_CONSEQUENCE = 'They will have no GitHub key: their PR checks will fail until a key is assigned.'

const WORKSTREAM_PREFIX = 'ws:'
const NAMESPACE_PREFIX = 'ns:'

type KeyForm = { kind: 'create' } | { kind: 'edit'; keyId: string }

/**
 * A destination a key can serve: an AgentOS namespace, with the workstream the server already holds for it, if any.
 * The selection identity is `key`; ids stay the technical identity, the label is display only.
 */
interface KeyTarget {
  /** `ws:<workstreamId>` or `ns:<namespaceId>` (namespace that has no workstream yet). */
  key: string
  /** `null` = namespace without workstream: the server initializes it when the assignment is saved. */
  workstreamId: string | null
  namespaceId: string | null
  label: string
  status: GitHubKeyWorkstream['status'] | null
  githubKeyId: string | null
}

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

function sameId(a: string, b: string): boolean {
  return a.toLowerCase() === b.toLowerCase()
}

function withPrefix(prefix: string, ids: readonly string[]): string[] {
  return ids.map((id) => `${prefix}${id}`)
}

function withoutPrefix(prefix: string, keys: readonly string[]): string[] {
  return keys.filter((key) => key.startsWith(prefix)).map((key) => key.slice(prefix.length))
}

function readConflicts(error: FactoryApiError): GitHubKeyTransferConflict[] {
  const raw = error.details?.['conflicts']
  return Array.isArray(raw) ? (raw as GitHubKeyTransferConflict[]) : []
}

function plural(count: number, noun: string): string {
  return `${count} ${noun}${count === 1 ? '' : 's'}`
}

/**
 * Named GitHub keys of the organization, assigned to namespaces, used by the deterministic PR checks step.
 *
 * A key holds one token, verified against GitHub when saved and never shown back (only a masked hint). A key may serve
 * several namespaces; a namespace has at most one key. There is no global fallback: a namespace without a key has its
 * PR checks refused. Namespaces are shown by their AgentOS name, including those that never had a run (the server
 * initializes their workstream when the assignment is saved, without starting any run; opening the panel writes
 * nothing). Taking a namespace from another key is a transfer the server only accepts once explicitly confirmed, and
 * removing namespaces from a key or deleting it is confirmed first, listing the namespaces impacted.
 */
@Component({
  selector: 'sf-github-keys-panel',
  imports: [
    FormsModule,
    ButtonDirective,
    CheckDirective,
    ControlDirective,
    FieldsetComponent,
    FormFieldComponent,
    IconButtonDirective,
    MatIconModule,
    NoticeComponent,
    SpinnerComponent,
    EmptyStateComponent,
    StatusComponent,
    SurfaceDirective,
  ],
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

  /** Why the namespace list could not be read; namespaces without a workstream cannot be picked meanwhile. */
  protected readonly namespacesError = computed(() => {
    const error = this.state.namespacesError()
    return error ? apiMessage(error, 'Unable to list the namespaces.') : null
  })

  /**
   * Every destination, by name: each accessible AgentOS namespace (with its workstream when it has one), plus the
   * existing workstreams whose namespace is not in the user's list (legacy or inaccessible) under their stored name, so
   * an existing assignment is never hidden. Without a catalog, only the existing workstreams.
   */
  protected readonly targets = computed<KeyTarget[]>(() => {
    const workstreams = this.state.overview()?.workstreams ?? []
    const catalog = this.state.namespaces() ?? []
    const byNamespace = new Map<string, GitHubKeyWorkstream>()
    for (const workstream of workstreams) {
      const id = workstream.namespaceId?.toLowerCase()
      if (id && !byNamespace.has(id)) byNamespace.set(id, workstream)
    }
    const consumed = new Set<string>()
    const targets: KeyTarget[] = []
    const ofWorkstream = (workstream: GitHubKeyWorkstream, label: string, namespaceId: string | null): KeyTarget => ({
      key: `${WORKSTREAM_PREFIX}${workstream.workstreamId}`,
      workstreamId: workstream.workstreamId,
      namespaceId,
      label,
      status: workstream.status,
      githubKeyId: workstream.githubKeyId,
    })
    for (const namespace of catalog) {
      const workstream = byNamespace.get(namespace.id.toLowerCase())
      if (workstream && !consumed.has(workstream.workstreamId)) {
        consumed.add(workstream.workstreamId)
        targets.push(ofWorkstream(workstream, namespace.name, namespace.id))
      } else {
        targets.push({
          key: `${NAMESPACE_PREFIX}${namespace.id}`,
          workstreamId: null,
          namespaceId: namespace.id,
          label: namespace.name,
          status: null,
          githubKeyId: null,
        })
      }
    }
    for (const workstream of workstreams) {
      if (!consumed.has(workstream.workstreamId)) {
        targets.push(ofWorkstream(workstream, workstream.name, workstream.namespaceId ?? null))
      }
    }
    targets.sort((left, right) => left.label.localeCompare(right.label))
    const counts = new Map<string, number>()
    for (const target of targets) counts.set(target.label, (counts.get(target.label) ?? 0) + 1)
    return targets.map((target) =>
      (counts.get(target.label) ?? 0) > 1
        ? { ...target, label: `${target.label} · ${(target.namespaceId ?? target.workstreamId ?? '').slice(0, 8)}` }
        : target
    )
  })

  private readonly workstreamLabels = computed(
    () =>
      new Map(
        this.targets()
          .filter((target) => target.workstreamId !== null)
          .map((target) => [target.workstreamId as string, target.label])
      )
  )

  /** Keys sorted as the server sent them, each with the names of its namespaces. */
  protected readonly rows = computed(() => {
    const overview = this.state.overview()
    if (!overview) return []
    return overview.keys.map((key) => ({
      key,
      pill: STATUS_PILLS[key.status],
      login: key.login ? `@${key.login}` : null,
      workstreamNames: key.workstreamIds.map((id) => this.labelOfWorkstream(id)),
    }))
  })

  /** Live namespaces (with a workstream) that no key serves: their PR checks are refused. */
  protected readonly keyless = computed<KeyTarget[]>(() =>
    this.targets().filter(
      (target) => target.workstreamId !== null && target.githubKeyId === null && target.status !== 'archived'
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
  /** Keys of the selected {@link KeyTarget}s. */
  protected readonly selectedTargetKeys = signal<string[]>([])
  protected readonly formError = signal<string | null>(null)

  /** Result of the last test / delete / save: a notice under the table. */
  protected readonly feedback = signal<Feedback | null>(null)

  /** The `ds-notice` tone of a feedback tone (`warn` is the `warning` tone). */
  protected feedbackTone(tone: Feedback['tone']): NoticeTone {
    return tone === 'warn' ? 'warning' : tone
  }

  protected readonly editedKey = computed(() => {
    const form = this.form()
    return form?.kind === 'edit' ? (this.state.overview()?.keys.find((key) => key.keyId === form.keyId) ?? null) : null
  })

  /** Target keys the edited key holds today. */
  private readonly heldTargetKeys = computed(() => withPrefix(WORKSTREAM_PREFIX, this.editedKey()?.workstreamIds ?? []))

  /**
   * Targets offered in the form: every namespace, minus the archived workstreams the edited key does not already hold.
   * A namespace without a workstream is always offered.
   */
  protected readonly selectableTargets = computed(() => {
    const held = this.heldTargetKeys()
    return this.targets().filter((target) => target.status !== 'archived' || held.includes(target.key))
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
      !sameSet(this.selectedTargetKeys(), this.heldTargetKeys())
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
    this.resetForm({ kind: 'edit', keyId: key.keyId }, key.name, withPrefix(WORKSTREAM_PREFIX, key.workstreamIds))
  }

  protected closeForm(): void {
    this.form.set(null)
    this.formName.set('')
    this.formToken.set('')
    this.tokenVisible.set(false)
    this.selectedTargetKeys.set([])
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

  protected toggleTarget(targetKey: string, selected: boolean): void {
    this.formError.set(null)
    this.selectedTargetKeys.update((keys) => {
      const without = keys.filter((key) => key !== targetKey)
      return selected ? [...without, targetKey] : without
    })
  }

  /** What the key currently used by a target is, for the form: none, this key, or another key (a transfer). */
  protected targetHint(target: KeyTarget): string {
    if (target.githubKeyId === null) return 'no key'
    const form = this.form()
    if (form?.kind === 'edit' && target.githubKeyId === form.keyId) return 'this key'
    return `uses “${this.keyNames().get(target.githubKeyId) ?? target.githubKeyId}” — transfer`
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
    const selected = this.selectedTargetKeys()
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
        const removed = (current?.workstreamIds ?? []).filter((id) => !selected.includes(`${WORKSTREAM_PREFIX}${id}`))
        if (removed.length > 0 && !(await this.confirmUnassign(current?.name ?? name, removed))) return
        const changes: { name?: string; token?: string } = {}
        if (current && name !== current.name) changes.name = name
        if (token) changes.token = token
        if (Object.keys(changes).length > 0) {
          saved = await firstValueFrom(this.state.update(keyId, changes))
          if (changes.token) this.afterTokenStored()
        }
      }
      const held = withPrefix(
        WORKSTREAM_PREFIX,
        this.state.overview()?.keys.find((key) => key.keyId === keyId)?.workstreamIds ?? []
      )
      if (
        !sameSet(selected, held) &&
        !(await this.assign(
          keyId,
          name,
          withoutPrefix(WORKSTREAM_PREFIX, selected),
          withoutPrefix(NAMESPACE_PREFIX, selected)
        ))
      ) {
        this.formError.set('Transfer cancelled — the namespaces of this key were not changed.')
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

  /** Deletes the key after a confirmation that lists the namespaces left without a key. */
  protected async remove(key: GitHubKey): Promise<void> {
    if (this.busy()) return
    const impacted = this.workstreamNames(key.workstreamIds)
    const confirmed = await this.confirm({
      title: `Delete GitHub key “${key.name}”?`,
      message:
        impacted.length === 0
          ? 'No namespace uses this key.'
          : `${plural(impacted.length, 'namespace')} will lose this key. ${NO_KEY_CONSEQUENCE}`,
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
              ? `GitHub key “${key.name}” deleted. ${plural(result.unassignedWorkstreamIds.length, 'namespace')} left without a key.`
              : `GitHub key “${key.name}” deleted.`,
        })
      },
      error: (error: FactoryApiError) =>
        this.feedback.set({ tone: 'error', text: apiMessage(error, 'Unable to delete the key.') }),
    })
  }

  /**
   * Sets the targets of the key: existing workstreams and namespaces without workstream (initialized by the server, never
   * with a run). A namespace held by another key makes the server answer 409 `GITHUB_KEY_TRANSFER_REQUIRED` without
   * writing anything; the request is then resent, same lists, with `transfer: true` only once the administrator
   * confirmed. Resolves false when the transfer is declined.
   */
  private async assign(
    keyId: string,
    keyName: string,
    workstreamIds: string[],
    namespaceIds: string[]
  ): Promise<boolean> {
    try {
      await firstValueFrom(this.state.assign(keyId, workstreamIds, namespaceIds, false))
      return true
    } catch (error) {
      const failure = error as FactoryApiError
      if (failure.code !== TRANSFER_REQUIRED) throw failure
      const conflicts = readConflicts(failure)
      const sources = [...new Set(conflicts.map((conflict) => conflict.currentKeyName))]
      const confirmed = await this.confirm({
        title: `Transfer ${plural(conflicts.length, 'namespace')} from ${
          sources.length === 1 ? `“${sources[0]}”` : 'other keys'
        } to “${keyName}”?`,
        message: `These namespaces already use another GitHub key. They will use “${keyName}” instead and the other key loses them.`,
        detail: conflicts
          .map((conflict) => `${this.conflictLabel(conflict)} (from ${conflict.currentKeyName})`)
          .join(', '),
        confirmLabel: 'Transfer',
      })
      if (!confirmed) return false
      await firstValueFrom(this.state.assign(keyId, workstreamIds, namespaceIds, true))
      return true
    }
  }

  private confirmUnassign(keyName: string, workstreamIds: string[]): Promise<boolean> {
    const names = this.workstreamNames(workstreamIds)
    return this.confirm({
      title: `Remove ${plural(names.length, 'namespace')} from “${keyName}”?`,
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
          ...dsDialogSize('sm'),
          data,
        })
        .afterClosed()
    ).then((result) => result === true)
  }

  /**
   * The name shown for a workstream everywhere: the AgentOS namespace name when known, else its stored name, else its id.
   */
  private labelOfWorkstream(workstreamId: string): string {
    return (
      this.workstreamLabels().get(workstreamId) ??
      this.state.overview()?.workstreams.find((workstream) => workstream.workstreamId === workstreamId)?.name ??
      workstreamId
    )
  }

  /** Name of a transfer conflict: by workstream, else by namespace in the catalog, else the stored workstream name. */
  private conflictLabel(conflict: GitHubKeyTransferConflict): string {
    const byWorkstream = this.workstreamLabels().get(conflict.workstreamId)
    if (byWorkstream) return byWorkstream
    const namespaceId = conflict.namespaceId
    const namespace = namespaceId
      ? (this.state.namespaces() ?? []).find((candidate) => sameId(candidate.id, namespaceId))
      : undefined
    return namespace?.name ?? conflict.workstreamName
  }

  private workstreamNames(workstreamIds: string[]): string[] {
    return workstreamIds.map((id) => this.labelOfWorkstream(id))
  }

  private isEditing(keyId: string): boolean {
    const form = this.form()
    return form?.kind === 'edit' && form.keyId === keyId
  }

  private afterTokenStored(): void {
    this.formToken.set('')
    this.tokenVisible.set(false)
  }

  private resetForm(form: KeyForm, name: string, targetKeys: string[]): void {
    this.form.set(form)
    this.formName.set(name)
    this.formToken.set('')
    this.tokenVisible.set(false)
    this.selectedTargetKeys.set([...targetKeys])
    this.formError.set(null)
  }
}
