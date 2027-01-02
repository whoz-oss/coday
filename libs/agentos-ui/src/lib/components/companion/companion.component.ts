import { ChangeDetectionStrategy, Component, DestroyRef, effect, inject, input, signal, untracked } from '@angular/core'
import { takeUntilDestroyed } from '@angular/core/rxjs-interop'
import { CaseControllerService } from '@whoz-oss/agentos-api-client'
import { ButtonDirective, EmptyStateComponent, IconButtonDirective } from '@whoz-oss/design-system'
import { ConfirmationDelegationApiService } from '../../services/confirmation-delegation-api.service'
import { ConfirmationAnswerability } from '../../services/confirmation-delegation.models'
import { CompanionNavigationService } from '../../services/companion-navigation.service'
import {
  CompanionStateService,
  CaseGroup,
  ConfirmationNotification,
  QuestionNotification,
} from '../../services/companion-state.service'
import { NotificationPresentationPipe } from '../../pipes/notification-presentation.pipe'

/**
 * Companion notification renderer — displayed inside the Document Picture-in-Picture
 * window by CompanionPipService.
 *
 * This component is now a pure renderer: it reads notification groups from
 * CompanionStateService (which runs in the main document context) and delegates
 * all state mutations back to it. The SSE subscription, sub-case filtering, and
 * PiP window lifecycle are all managed by CompanionStateService, solving the
 * chicken-and-egg problem where the SSE listener previously lived inside this
 * component (which only exists once the PiP is already open).
 */
@Component({
  selector: 'agentos-companion',
  imports: [ButtonDirective, EmptyStateComponent, IconButtonDirective, NotificationPresentationPipe],
  templateUrl: './companion.component.html',
  styleUrl: './companion.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class CompanionComponent {
  private readonly companionState = inject(CompanionStateService)
  private readonly caseController = inject(CaseControllerService)
  private readonly companionNav = inject(CompanionNavigationService)
  private readonly delegationApi = inject(ConfirmationDelegationApiService)
  private readonly destroyRef = inject(DestroyRef)

  /** Notification groups — read directly from the shared service signal. */
  protected readonly groups = this.companionState.groups

  /**
   * Whether the user may answer each pending confirmation, by the id of its notification: asked of the server, which
   * applies the delegation rules with the settings as they are now. A card whose answer is not known yet, or could not
   * be read, keeps its buttons (the server still refuses a wrong answer): only a known "no" replaces them with the name
   * of the user whose run it is.
   */
  protected readonly answerability = signal<Record<string, ConfirmationAnswerability>>({})
  private readonly asked = new Set<string>()

  constructor() {
    // Asks once per confirmation card, when it first shows. Never from the template: a read must not send a request.
    effect(() => {
      const confirmations = this.groups()
        .flatMap((group) => group.notifications)
        .filter((n): n is ConfirmationNotification => n.kind === 'confirmation')
      untracked(() => confirmations.forEach((n) => this.askAnswerability(n)))
    })
  }

  private askAnswerability(n: ConfirmationNotification): void {
    if (this.asked.has(n.id) || !n.sourceEventId) return
    this.asked.add(n.id)
    this.delegationApi
      .answerability(n.caseId, n.sourceEventId)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (result) => this.answerability.update((all) => ({ ...all, [n.id]: result })),
        error: () => undefined,
      })
  }

  /**
   * Created by CompanionPipService synchronously inside the triggering click handler
   * (before the requestWindow() await) so the browser's autoplay policy treats beeps
   * played later as still tied to that user gesture.
   */
  readonly audioContext = input<AudioContext | null>(null)

  /** The known answerability of a confirmation card, or null while it is not known (the buttons stay). */
  protected answerabilityOf(n: ConfirmationNotification): ConfirmationAnswerability | null {
    return this.answerability()[n.id] ?? null
  }

  // ---------------------------------------------------------------------------
  // User interactions
  // ---------------------------------------------------------------------------

  protected dismissGroup(caseId: string): void {
    this.companionState.dismissGroup(caseId)
  }

  protected dismissOne(caseId: string, notifId: string, event: Event): void {
    event.stopPropagation()
    this.companionState.removeNotification(caseId, notifId)
  }

  protected jumpToCase(group: CaseGroup): void {
    this.companionNav.navigateTo(group.namespaceId, group.caseId)
    const hasBlocking = group.notifications.some((n) => n.blocking)
    if (!hasBlocking) {
      this.companionState.dismissGroup(group.caseId)
    }
  }

  protected approve(n: ConfirmationNotification): void {
    this.respond(n, 'yes')
  }

  protected deny(n: ConfirmationNotification): void {
    this.respond(n, 'no')
  }

  protected answerQuestion(n: QuestionNotification, option: string): void {
    this.respond(n, option)
  }

  /**
   * Answers the question or the confirmation of [n]. The answer is posted against the event the agent is waiting on
   * (`sourceEventId`), not against the notification, whose id is another record's. The card goes at once; the
   * notification is resolved by the server when the answer is stored, which clears it in the bell too.
   */
  private respond(n: QuestionNotification | ConfirmationNotification, content: string): void {
    this.companionState.removeNotification(n.caseId, n.id)
    this.caseController.addMessageCase(n.caseId, { content, answerToEventId: n.sourceEventId }).subscribe({
      error: (err) => console.error('[Companion] failed to send response', err),
    })
  }

  // ---------------------------------------------------------------------------
  // Audio
  // ---------------------------------------------------------------------------

  playAlertBeep(): void {
    const ctx = this.audioContext()
    if (!ctx) return
    try {
      const oscillator = ctx.createOscillator()
      const gain = ctx.createGain()
      oscillator.type = 'sine'
      oscillator.frequency.value = 880
      gain.gain.setValueAtTime(0.15, ctx.currentTime)
      gain.gain.exponentialRampToValueAtTime(0.0001, ctx.currentTime + 0.25)
      oscillator.connect(gain)
      gain.connect(ctx.destination)
      oscillator.start()
      oscillator.stop(ctx.currentTime + 0.25)
    } catch (err) {
      console.warn('[Companion] failed to play alert beep', err)
    }
  }
}
