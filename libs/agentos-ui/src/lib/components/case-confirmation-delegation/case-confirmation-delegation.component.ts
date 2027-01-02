import { ChangeDetectionStrategy, Component, computed, DestroyRef, effect, inject, input, signal, untracked } from '@angular/core'
import { takeUntilDestroyed } from '@angular/core/rxjs-interop'
import { HttpErrorResponse } from '@angular/common/http'
import { Case, CaseControllerService, NamespaceControllerService } from '@whoz-oss/agentos-api-client'
import { ButtonDirective, ControlDirective, NoticeComponent, PanelSectionComponent } from '@whoz-oss/design-system'
import { catchError, forkJoin, of } from 'rxjs'
import { ConfirmationDelegationApiService } from '../../services/confirmation-delegation-api.service'
import {
  CASE_DELEGATION_OPTIONS,
  ConfirmationDelegation,
  ConfirmationDelegationMode,
  formatToolPatterns,
  isToolPattern,
  narrowsNamespaceList,
  parseToolPatterns,
} from '../../services/confirmation-delegation.models'

/** The case and the namespace as the generated client carries them, plus the fields it only has once regenerated. */
type WithDelegation = { confirmationDelegation?: ConfirmationDelegation | null }
type NamespaceItemWithDelegation = { id: string; confirmationDelegationEffective?: ConfirmationDelegation | null }

/**
 * Who may answer the tool confirmations of this case, besides the user each run acts for.
 *
 * Shown only when the namespace decides it per case (`PER_CASE`): then each case starts at "only the user the run acts
 * for" and can allow case administrators, for a list of tools that can only narrow the one of the namespace. Under any
 * other namespace setting the case has no say and the component shows nothing.
 *
 * It is read when an answer is given, so a change applies to the confirmations already pending.
 */
@Component({
  selector: 'agentos-case-confirmation-delegation',
  imports: [ButtonDirective, ControlDirective, NoticeComponent, PanelSectionComponent],
  changeDetection: ChangeDetectionStrategy.OnPush,
  template: `
    @if (perCase()) {
      <ds-panel-section
        class="case-delegation"
        heading="Tool confirmations"
        hint="who can approve or reject what an agent asks to do"
      >
        <select
          dsControl
          aria-label="Who can answer a tool confirmation of this case"
          (change)="onModeChange($event)"
        >
          @for (option of options; track option.value) {
            <option [value]="option.value" [selected]="option.value === mode()">{{ option.label }}</option>
          }
        </select>

        @if (mode() === 'ALLOW') {
          <textarea
            dsControl
            rows="3"
            aria-label="Tools administrators can answer for"
            [placeholder]="namespaceTools().length > 0 ? namespaceTools().join(', ') : 'GITHUB__*'"
            [value]="tools()"
            (input)="onToolsInput($event)"
          ></textarea>
          <p class="case-delegation__hint">
            One tool per line, inside what the namespace allows{{
              namespaceTools().length > 0 ? ': ' + namespaceTools().join(', ') : ''
            }}. Empty means every tool the namespace allows. A tool that runs with a user's own account must be named
            exactly.
          </p>
        }

        @if (validationMessage(); as message) {
          <ds-notice tone="warning">{{ message }}</ds-notice>
        }
        @if (errorMessage(); as message) {
          <ds-notice>{{ message }}</ds-notice>
        }

        <button dsButton variant="primary" type="button" [disabled]="!canSave()" (click)="save()">Save</button>
      </ds-panel-section>
    }
  `,
})
export class CaseConfirmationDelegationComponent {
  private readonly destroyRef = inject(DestroyRef)
  private readonly caseController = inject(CaseControllerService)
  private readonly namespaceController = inject(NamespaceControllerService)
  private readonly api = inject(ConfirmationDelegationApiService)

  readonly caseId = input.required<string>()
  readonly namespaceId = input.required<string>()

  protected readonly options = CASE_DELEGATION_OPTIONS

  /** The namespace setting: the component only appears under `PER_CASE`, and narrows its tool list. */
  private readonly namespaceDelegation = signal<ConfirmationDelegation | null>(null)
  protected readonly perCase = computed(() => this.namespaceDelegation()?.mode === 'PER_CASE')
  protected readonly namespaceTools = computed(() => this.namespaceDelegation()?.allowedTools ?? [])

  protected readonly mode = signal<Exclude<ConfirmationDelegationMode, 'PER_CASE'>>('DISALLOW')
  protected readonly tools = signal('')
  private readonly saved = signal<{ mode: string; tools: string }>({ mode: 'DISALLOW', tools: '' })
  protected readonly errorMessage = signal<string | null>(null)
  private readonly saving = signal(false)

  private readonly typedTools = computed(() => (this.mode() === 'ALLOW' ? parseToolPatterns(this.tools()) : []))

  /** What the server would refuse, said before the click; the server stays the judge. */
  protected readonly validationMessage = computed(() => {
    if (this.mode() !== 'ALLOW') return null
    const bad = this.typedTools().filter((tool) => !isToolPattern(tool))
    if (bad.length > 0) return `Not a tool name or an integration wildcard: ${bad.join(', ')}`
    if (!narrowsNamespaceList(this.typedTools(), this.namespaceTools())) {
      return 'A case can only narrow the tools the namespace allows.'
    }
    return null
  })

  protected readonly canSave = computed(
    () =>
      !this.saving() &&
      this.validationMessage() === null &&
      (this.mode() !== this.saved().mode || formatToolPatterns(this.typedTools()) !== this.saved().tools)
  )

  constructor() {
    effect(() => {
      this.caseId()
      this.namespaceId()
      untracked(() => this.load())
    })
  }

  private load(): void {
    forkJoin({
      case: this.caseController.getByIdCase(this.caseId()),
      namespaces: this.namespaceController.listAllNamespace().pipe(catchError(() => of([]))),
    })
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: ({ case: loaded, namespaces }) => {
          const namespace = (namespaces as NamespaceItemWithDelegation[]).find((n) => n.id === this.namespaceId())
          this.namespaceDelegation.set(namespace?.confirmationDelegationEffective ?? null)
          this.apply((loaded as Case & WithDelegation).confirmationDelegation ?? null)
        },
        error: () => this.namespaceDelegation.set(null),
      })
  }

  private apply(delegation: ConfirmationDelegation | null): void {
    const mode = delegation?.mode === 'ALLOW' ? 'ALLOW' : 'DISALLOW'
    const tools = formatToolPatterns(delegation?.allowedTools)
    this.mode.set(mode)
    this.tools.set(tools)
    this.saved.set({ mode, tools })
  }

  protected onModeChange(event: Event): void {
    this.mode.set((event.target as HTMLSelectElement).value === 'ALLOW' ? 'ALLOW' : 'DISALLOW')
  }

  protected onToolsInput(event: Event): void {
    this.tools.set((event.target as HTMLTextAreaElement).value)
  }

  protected save(): void {
    if (!this.canSave()) return
    this.saving.set(true)
    this.errorMessage.set(null)
    const delegation: ConfirmationDelegation = { mode: this.mode(), allowedTools: this.typedTools() }
    this.api
      .setCaseDelegation(this.caseId(), delegation)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: () => {
          this.saving.set(false)
          this.apply(delegation)
        },
        error: (err: unknown) => {
          this.saving.set(false)
          this.errorMessage.set(
            (err as HttpErrorResponse)?.error?.message ?? 'The setting could not be saved: the server refused it.'
          )
        },
      })
  }
}
