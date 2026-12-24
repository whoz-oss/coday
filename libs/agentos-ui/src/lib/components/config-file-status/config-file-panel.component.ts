import {
  booleanAttribute,
  ChangeDetectionStrategy,
  Component,
  computed,
  DestroyRef,
  inject,
  input,
  output,
  signal,
} from '@angular/core'
import { takeUntilDestroyed, toObservable, toSignal } from '@angular/core/rxjs-interop'
import { ActivatedRoute } from '@angular/router'
import { HttpErrorResponse } from '@angular/common/http'
import {
  ConfigFile,
  ConfigFileDiff,
  ConfigFileDiffEntry,
  ConfigFileKindEnum,
  ConfigFileStateEnum,
} from '@whoz-oss/agentos-api-client'
import {
  ButtonDirective,
  CardComponent,
  ConfirmDialogComponent,
  DefinitionListDirective,
  DisclosureComponent,
  FormActionsComponent,
  NoticeComponent,
  SpinnerComponent,
} from '@whoz-oss/design-system'
import {
  catchError,
  combineLatest,
  distinctUntilChanged,
  forkJoin,
  from,
  map,
  Observable,
  of,
  startWith,
  Subject,
  switchMap,
} from 'rxjs'
import { ConfigFilesService } from '../../services/config-files.service'
import { NamespaceRoleStateService } from '../../services/namespace-role-state.service'
import { ConfigFileDiffRow, configFileDiffRows } from './config-file-diff-rows'

type Action = 'write' | 'discard'

/** Fields of the file that Write to file does not take from the copy, and why. */
interface IgnoredFields {
  readonly label: string
  readonly fields: readonly string[]
  readonly reason: string
  /** True when the write removes them from the file. */
  readonly lost: boolean
}

interface FileView {
  readonly path: string
  readonly heading: string
  readonly rows: readonly ConfigFileDiffRow[]
}

const PREFIX: Record<ConfigFileDiffRow['kind'], string> = { same: '  ', removed: '− ', added: '+ ', skipped: '⋯ ' }

/**
 * On the form of a config defined by a file of the namespace (#1673):
 * - read from its file: says that saving it here creates a database copy that masks the file;
 * - a database copy that masks its file: shows what Write to file would change in the file (only the
 *   fields the copy changes) and what it leaves alone, and lets the user write the copy to the file or
 *   discard the changes made in AgentOS. The form's Export as YAML is the way to keep them by hand. Once
 *   the copy is gone it emits [settled], for the form to leave a page whose config no longer exists;
 * - a file AgentOS cannot edit field by field: shows the copy in the file format instead, and what of the
 *   file the copy does not hold, for the user to carry the changes over by hand.
 */
@Component({
  selector: 'agentos-config-file-panel',
  imports: [
    ButtonDirective,
    CardComponent,
    ConfirmDialogComponent,
    DefinitionListDirective,
    DisclosureComponent,
    FormActionsComponent,
    NoticeComponent,
    SpinnerComponent,
  ],
  changeDetection: ChangeDetectionStrategy.OnPush,
  templateUrl: './config-file-panel.component.html',
  styleUrl: './config-file-panel.component.scss',
})
export class ConfigFilePanelComponent {
  /** The entry of the edited config in the namespace's config files, if a file defines it. */
  readonly file = input<ConfigFile | undefined>()
  /** Singular noun of the config, e.g. `agent config`. */
  readonly noun = input.required<string>()
  /** True when saving a config read from its file creates a database copy (agents): the form then says so. */
  readonly savingCreatesCopy = input(false, { transform: booleanAttribute })
  /** The database copy is gone: AgentOS reads the file again. */
  readonly settled = output<void>()

  private readonly service = inject(ConfigFilesService)
  private readonly destroyRef = inject(DestroyRef)
  private readonly namespaceId = inject(ActivatedRoute).snapshot.params['namespaceId'] as string | undefined

  /**
   * Write to file is the server's WRITE level (namespace Admin): the file's folder may be shared with other
   * namespaces. A Maintainer keeps the diff and Discard.
   */
  protected readonly mayWriteToFile = toSignal(
    this.namespaceId ? inject(NamespaceRoleStateService).isAdminOfNamespace$(this.namespaceId) : of(false),
    { initialValue: false }
  )

  protected readonly fileState = ConfigFileStateEnum.FILE
  protected readonly diff = signal<ConfigFileDiff | null>(null)
  protected readonly loading = signal(false)
  protected readonly loadError = signal(false)
  protected readonly pending = signal<Action | null>(null)
  protected readonly busy = signal(false)
  protected readonly actionError = signal<string | null>(null)
  private readonly lineDiff = signal<((before: string, after: string) => ConfigFileDiffRow[]) | null>(null)
  private readonly opened = signal<ReadonlySet<string>>(new Set())
  private readonly reload$ = new Subject<void>()

  /** One block per file that differs: the config's file, and the resources of a skill. */
  protected readonly views = computed<FileView[]>(() => {
    const result = this.diff()
    const rows = this.lineDiff()
    if (!result || !rows) return []
    return result.files
      .filter((entry) => entry.fileContent !== entry.configContent)
      .map((entry) => ({
        path: entry.path,
        // A single file is already named by the card; a skill's files need their own names.
        heading:
          result.files.length > 1
            ? `${entry.path} · ${this.statusOf(entry)}`
            : result.editByHand
              ? 'What this copy changes'
              : 'What Write to file changes',
        rows: rows(entry.fileContent ?? '', entry.configContent ?? ''),
      }))
  })
  protected readonly canWrite = computed(() => (this.diff()?.cannotWrite ?? []).length === 0)
  /** AgentOS cannot edit the file field by field: the diff shows the copy, to carry over by hand. */
  protected readonly editByHand = computed(() => this.diff()?.editByHand === true)
  protected readonly ignoredTitle = computed(() =>
    this.editByHand() ? 'Not in this copy' : 'Ignored by Write to file'
  )
  protected readonly canDiscard = computed(() => (this.diff()?.cannotDiscard ?? []).length === 0)
  protected readonly confirmation = computed(() => this.confirmationOf(this.pending()))
  /** The forms of agents, integrations and prompts end with Export as YAML; a skill's form has none. */
  protected readonly exportable = computed(() => this.file()?.kind !== ConfigFileKindEnum.SKILL)

  constructor() {
    const overriding = toObservable(this.file).pipe(
      map((file) => (file?.state === ConfigFileStateEnum.OVERRIDDEN ? file : undefined)),
      distinctUntilChanged((a, b) => a?.configId === b?.configId && a?.path === b?.path)
    )
    combineLatest([overriding, this.reload$.pipe(startWith(undefined))])
      .pipe(
        switchMap(([file]) => (file ? this.load(file) : of(null))),
        takeUntilDestroyed(this.destroyRef)
      )
      .subscribe()
  }

  protected isOpen(path: string): boolean {
    return this.opened().has(path)
  }

  protected toggle(path: string): void {
    const next = new Set(this.opened())
    if (!next.delete(path)) next.add(path)
    this.opened.set(next)
  }

  protected prefix(row: ConfigFileDiffRow): string {
    return PREFIX[row.kind]
  }

  protected run(): void {
    const action = this.pending()
    const file = this.file()
    const result = this.diff()
    this.pending.set(null)
    if (!action || !file || !result) return
    this.busy.set(true)
    this.actionError.set(null)
    const request =
      action === 'write' && result.modified
        ? this.service.writeToFile(file.kind, file.configId, result.hash)
        : this.service.discard(file.kind, file.configId)
    request.pipe(takeUntilDestroyed(this.destroyRef)).subscribe({
      next: (outcome) => {
        this.busy.set(false)
        if (outcome.copyDeleted) this.settled.emit()
        else this.actionError.set(outcome.message ?? 'The database copy could not be deleted.')
      },
      error: (error: unknown) => {
        this.busy.set(false)
        this.actionError.set(messageOf(error))
        // The file changed: show the differences with what it holds now.
        if (error instanceof HttpErrorResponse && error.status === 409) this.reload$.next()
      },
    })
  }

  protected statusOf(entry: ConfigFileDiffEntry): string {
    if (entry.fileContent == null) return 'only in this copy'
    if (entry.configContent == null) return 'only in the file'
    return 'differs'
  }

  private load(file: ConfigFile): Observable<ConfigFileDiff | null> {
    this.loading.set(true)
    this.loadError.set(false)
    return forkJoin([this.service.diff(file.kind, file.configId), from(import('diff'))]).pipe(
      map(([result, jsdiff]) => {
        this.lineDiff.set((before, after) => configFileDiffRows(jsdiff.diffLines(before, after)))
        this.diff.set(result)
        const first = result.files.find((entry) => entry.fileContent !== entry.configContent)
        this.opened.set(new Set(first ? [first.path] : []))
        this.loading.set(false)
        return result
      }),
      catchError(() => {
        this.loadError.set(true)
        this.loading.set(false)
        return of(null)
      })
    )
  }

  /**
   * What of the file the write leaves alone, or removes with a field the copy changes. For a file to edit
   * by hand, what of the file the copy does not hold, for the user to keep.
   */
  protected readonly ignored = computed<IgnoredFields[]>(() => {
    const result = this.diff()
    if (!result) return []
    const byHand = result.editByHand === true
    const groups: IgnoredFields[] = [
      {
        label: byHand ? 'Not read by AgentOS' : 'Kept in the file',
        fields: result.unread,
        reason: byHand
          ? 'Keep them when you edit the file: another tool may read them.'
          : 'AgentOS does not read them: another tool may.',
        lost: false,
      },
      {
        label: byHand ? 'Only in a file' : 'Kept in the file',
        fields: result.fileOnly ?? [],
        reason: byHand
          ? 'Keep them when you edit the file: this database copy runs without them.'
          : 'Only a file holds them: this database copy runs without them.',
        lost: false,
      },
      {
        label: 'Removed from the file',
        fields: result.lostOnWrite ?? [],
        reason: 'AgentOS does not read them, and they sit inside a field this copy changes.',
        lost: true,
      },
    ]
    return groups.filter((group) => group.fields.length > 0)
  })

  private lostSentence(result: ConfigFileDiff): string {
    const lost = result.lostOnWrite ?? []
    return lost.length > 0 ? ` It removes ${lost.join(', ')}, which sit inside a field this copy changes.` : ''
  }

  private confirmationOf(action: Action | null): {
    title: string
    message: string
    label: string
    destructive: boolean
  } {
    const result = this.diff()
    const path = result?.path ?? 'the file'
    const others = result?.alsoReadBy?.length
      ? ` The namespaces ${result.alsoReadBy.join(', ')} read the same folder: they get the new file too.`
      : ''
    if (action === 'write' && result?.modified) {
      return {
        title: `Write this ${this.noun()} to ${path}?`,
        message:
          `Only the fields this copy changes are written: the rest of the file, comments included, stays as it is.` +
          `${this.lostSentence(result)} Then the copy is deleted: AgentOS reads the file again. ` +
          `Commit the file as you usually do.${others}`,
        label: 'Write to file',
        destructive: false,
      }
    }
    if (result?.modified) {
      const keep = this.exportable() ? ' Export it as YAML first to keep them.' : ''
      return {
        title: 'Discard the changes?',
        message: `The changes made in AgentOS are lost and AgentOS reads ${path} again.${keep}`,
        label: 'Discard changes',
        destructive: true,
      }
    }
    return {
      title: 'Use the file again?',
      message: `This copy says the same as ${path}. It is deleted and AgentOS reads the file again.`,
      label: 'Use the file',
      destructive: false,
    }
  }
}

/** The server's explanation of a failed action, which is written for the user. */
function messageOf(error: unknown): string {
  const body = error instanceof HttpErrorResponse ? error.error : undefined
  const message = typeof body === 'object' && body && 'message' in body ? String(body.message) : undefined
  return message || 'The action failed. Try again.'
}
