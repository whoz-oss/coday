import {
  ChangeDetectionStrategy,
  Component,
  computed,
  DestroyRef,
  effect,
  ElementRef,
  inject,
  input,
  output,
  signal,
  untracked,
  viewChild,
} from '@angular/core'
import { HttpErrorResponse } from '@angular/common/http'
import { takeUntilDestroyed } from '@angular/core/rxjs-interop'
import { Case, NamespaceListItem } from '@whoz-oss/agentos-api-client'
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
 * ContinueCaseDialogComponent — the dialog of "Continue in…": the user picks the namespace in which the conversation of
 * a case goes on, and the server creates a new case there.
 *
 * Visibility is controlled by the host through [open]; it closes the dialog on [continued] and on [cancelled].
 *
 * **A retry never creates a second case.** The id of the case to create is chosen here, once per opening of the dialog
 * and per chosen namespace, and sent with every attempt: pressing Continue again after a failure, or twice in a row,
 * asks for the same case, which the server returns instead of creating another.
 *
 * Accessibility: `role="dialog"` and `aria-modal`, labelled by its title and described by its notice; Esc and a click on
 * the backdrop cancel, except while the case is being created; the progress and the error are announced.
 */
@Component({
  selector: 'agentos-continue-case-dialog',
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

  /** The new case, created. */
  readonly continued = output<Case>()

  /** The user gave up. */
  readonly cancelled = output<void>()

  private readonly selectedId = signal<string | null>(null)

  /** The chosen namespace: the one picked, else the first of the list. */
  protected readonly selected = computed<NamespaceListItem | null>(
    () => this.targets().find((target) => target.id === this.selectedId()) ?? this.targets()[0] ?? null
  )

  /** The case is being created: nothing can be changed, pressed or closed meanwhile. */
  protected readonly submitting = signal(false)

  /** Why the last attempt failed, shown in the dialog, which stays open. */
  protected readonly error = signal<string | null>(null)

  /** The id of the case the next attempt asks for. */
  private newCaseId = randomUuid()

  protected readonly titleId = `continue-case-title-${randomUuid()}`
  protected readonly noticeId = `continue-case-notice-${randomUuid()}`

  private readonly select = viewChild<ElementRef<HTMLSelectElement>>('targetSelect')

  constructor() {
    // A new opening starts clean: the first namespace, a new case id, no error.
    let wasOpen = false
    effect(() => {
      const isOpen = this.open()
      if (isOpen && !wasOpen) untracked(() => this.reset())
      wasOpen = isOpen
    })

    // The select is rendered with the dialog: the focus goes to the choice to make.
    effect(() => this.select()?.nativeElement.focus())
  }

  private reset(): void {
    this.selectedId.set(this.targets()[0]?.id ?? null)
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

  protected onContinue(): void {
    // Set before the request leaves: a second press, even in the same tick, finds the dialog busy.
    if (this.submitting()) return
    const target = this.selected()
    const caseId = this.caseId()
    if (!target || !caseId) return
    this.submitting.set(true)
    this.error.set(null)
    this.caseState
      .continueIn(caseId, target.id, this.newCaseId)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (created) => {
          this.submitting.set(false)
          this.continued.emit(created)
        },
        error: (err: unknown) => {
          this.submitting.set(false)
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

  protected onBackdropClick(event: MouseEvent): void {
    // Only a click on the backdrop itself dismisses; clicks bubbling up from the dialog do not.
    if (event.target === event.currentTarget) this.onCancel()
  }
}
