import {
  ChangeDetectionStrategy,
  Component,
  computed,
  DestroyRef,
  effect,
  inject,
  input,
  output,
  signal,
  untracked,
} from '@angular/core'
import { HttpErrorResponse } from '@angular/common/http'
import { takeUntilDestroyed } from '@angular/core/rxjs-interop'
import { Case, NamespaceListItem } from '@whoz-oss/agentos-api-client'
import {
  ButtonDirective,
  CheckDirective,
  ControlDirective,
  DialogComponent,
  FormFieldComponent,
  NoticeComponent,
  SpinnerComponent,
} from '@whoz-oss/design-system'
import { CaseStateService } from '../../services/case-state.service'

/**
 * A new random UUID. `crypto.randomUUID` exists only in secure contexts, and AgentOS is also served over plain http on a
 * LAN, where `getRandomValues` is all there is.
 */
function randomUuid(): string {
  if (typeof crypto.randomUUID === 'function') return crypto.randomUUID()
  const bytes = crypto.getRandomValues(new Uint8Array(16))
  bytes[6] = (bytes[6]! & 0x0f) | 0x40
  bytes[8] = (bytes[8]! & 0x3f) | 0x80
  const hex = Array.from(bytes, (byte) => byte.toString(16).padStart(2, '0')).join('')
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`
}

/**
 * ContinueCaseDialogComponent — the dialog of "Continue in a new case…": the user picks the namespace in which the
 * conversation of a case goes on (by default the namespace of the case itself), and the server creates a new case there.
 *
 * Visibility is controlled by the host through [open]; it closes the dialog on [continued] and on [cancelled].
 *
 * **A retry never creates a second case.** The id of the case to create is chosen here, once per opening of the dialog
 * and per request (chosen namespace, copy of the files), and sent with every attempt. When an attempt got no answer
 * from the server (a network failure, status 0) the case may exist: the same id is sent again and the server returns
 * it. When the server did answer (a refusal, an error) it created nothing or deleted what it had created, so the next
 * attempt gets a new id: the old one would only be refused as already used.
 *
 * Accessibility: drawn by `ds-dialog` (`role="dialog"`, `aria-modal`, labelled by its title, described by its lead
 * sentence, focus trapped and given back); Esc and a click on the backdrop cancel, except while the case is being
 * created; the progress and the error are announced.
 */
@Component({
  selector: 'agentos-continue-case-dialog',
  imports: [
    ButtonDirective,
    CheckDirective,
    ControlDirective,
    DialogComponent,
    FormFieldComponent,
    NoticeComponent,
    SpinnerComponent,
  ],
  templateUrl: './continue-case-dialog.component.html',
  styleUrl: './continue-case-dialog.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class ContinueCaseDialogComponent {
  private readonly caseState = inject(CaseStateService)
  private readonly destroyRef = inject(DestroyRef)

  /** Whether the dialog is shown. */
  readonly open = input(false)

  /** The case to continue. */
  readonly caseId = input<string | null>(null)

  /** The namespaces to choose from, in the order to show them: the first one is selected when the dialog opens. */
  readonly targets = input<NamespaceListItem[]>([])

  /** The namespace of the case: marked "(this namespace)", and the only one that needs no warning about admins. */
  readonly currentNamespaceId = input<string | null>(null)

  /** Name of the project of the case to continue, null for a namespace-level case. */
  readonly sourceProjectName = input<string | null>(null)

  /** The new case, created. */
  readonly continued = output<Case>()

  /** The user gave up. */
  readonly cancelled = output<void>()

  private readonly selectedId = signal<string | null>(null)

  /** The chosen namespace: the one picked, else the first of the list. */
  protected readonly selected = computed<NamespaceListItem | null>(
    () => this.targets().find((target) => target.id === this.selectedId()) ?? this.targets()[0] ?? null
  )

  /** Whether the chosen namespace is not the one of the case: its admins will see the new case. */
  protected readonly isOtherNamespace = computed(() => {
    const selected = this.selected()
    return selected !== null && selected.id !== this.currentNamespaceId()
  })

  /** Whether the new case stays in the project of the case: a continuation in the same namespace keeps it. */
  protected readonly staysInProject = computed(() => !this.isOtherNamespace() && !!this.sourceProjectName())

  /** Whether the new case leaves the project of the case: a project never spans namespaces. */
  protected readonly leavesProject = computed(() => this.isOtherNamespace() && !!this.sourceProjectName())

  /** Whether the files of the case are copied too: checked on every opening. */
  protected readonly includeFiles = signal(true)

  /** The case is being created: nothing can be changed, pressed or closed meanwhile. */
  protected readonly submitting = signal(false)

  /** Why the last attempt failed, shown in the dialog, which stays open. */
  protected readonly error = signal<string | null>(null)

  /** The id of the case the next attempt asks for. */
  private newCaseId = randomUuid()

  constructor() {
    // A new opening starts clean: the first namespace, a new case id, no error.
    let wasOpen = false
    effect(() => {
      const isOpen = this.open()
      if (isOpen && !wasOpen) untracked(() => this.reset())
      wasOpen = isOpen
    })
  }

  /** The label of a namespace in the select: the namespace of the case wins over the personal marker. */
  protected optionLabel(option: NamespaceListItem): string {
    if (option.id === this.currentNamespaceId()) return `${option.name} (this namespace)`
    return option.personal ? `${option.name} (personal)` : option.name
  }

  private reset(): void {
    this.selectedId.set(this.targets()[0]?.id ?? null)
    this.includeFiles.set(true)
    this.newCaseId = randomUuid()
    this.error.set(null)
    this.submitting.set(false)
  }

  /** Another namespace is another case to create: a new id, and the previous error does not apply any more. */
  protected onTargetChanged(event: Event): void {
    if (this.submitting()) return
    this.selectedId.set((event.target as HTMLSelectElement).value)
    this.newCaseId = randomUuid()
    this.error.set(null)
  }

  /** Copying the files or not is another request than the previous one: a new id, and no error carried over. */
  protected onIncludeFilesChanged(event: Event): void {
    if (this.submitting()) return
    this.includeFiles.set((event.target as HTMLInputElement).checked)
    this.newCaseId = randomUuid()
    this.error.set(null)
  }

  protected onContinue(): void {
    // Set before the request leaves: a second press, even in the same tick, finds the dialog busy.
    if (this.submitting()) return
    const target = this.selected()
    const caseId = this.caseId()
    if (!target || !caseId) return
    this.submitting.set(true)
    this.error.set(null)
    this.caseState
      .continueIn(caseId, target.id, this.newCaseId, this.includeFiles())
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (created) => {
          this.submitting.set(false)
          this.continued.emit(created)
        },
        error: (err: unknown) => {
          this.submitting.set(false)
          // No answer at all: the case may have been created, the retry must find it with the same id. Any answer
          // of the server means nothing is left under that id (refused, or created then deleted by the server).
          if (!(err instanceof HttpErrorResponse && err.status === 0)) this.newCaseId = randomUuid()
          this.error.set(
            `The case could not be created: ${(err instanceof HttpErrorResponse ? err.error?.message : null) ?? 'please try again'}`
          )
        },
      })
  }

  protected onCancel(): void {
    if (this.submitting()) return
    this.cancelled.emit()
  }
}
