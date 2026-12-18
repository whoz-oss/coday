import {
  ChangeDetectionStrategy,
  Component,
  computed,
  ElementRef,
  HostListener,
  inject,
  input,
  signal,
  viewChild,
} from '@angular/core'
import { AppVersionService } from '../../services/app-version.service'

/** Where the badge sits, which only changes how its popover is anchored. */
export type UpdateBadgeVariant = 'sidebar' | 'rail' | 'topbar'

/**
 * The "new version" badge: an icon that appears when a newer Coday build than the one this page runs has been deployed,
 * and the popover it opens ("Later" / "Reload").
 *
 * Self-contained, like the notification bell: it injects its own state, takes no data from its host, and renders
 * nothing while no update is available. The popover is `position: fixed` and clamped to the viewport. Nothing here
 * reloads by itself: only the "Reload" button does, as a plain page reload (the unsent-prompt confirmation applies).
 * Like the bell it is mounted several times at once, so whether a popover is open is the state of each instance.
 */
@Component({
  selector: 'agentos-update-badge',
  templateUrl: './update-badge.component.html',
  styleUrl: './update-badge.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class UpdateBadgeComponent {
  private readonly appVersion = inject(AppVersionService)

  readonly variant = input<UpdateBadgeVariant>('sidebar')

  protected readonly updateAvailable = this.appVersion.updateAvailable
  protected readonly isOpen = signal(false)
  protected readonly panelTop = signal(0)
  protected readonly panelLeft = signal(0)

  protected readonly label = computed(() => `New version available: v${this.appVersion.latest()?.version ?? ''}`)

  /** `vX → vY`; the full build ids when both releases have the same version number. */
  protected readonly change = computed(() => {
    const running = this.appVersion.running()
    const latest = this.appVersion.latest()
    if (!running || !latest) return ''
    return running.version === latest.version
      ? `${running.build} → ${latest.build}`
      : `v${running.version} → v${latest.version}`
  })

  private readonly button = viewChild<ElementRef<HTMLButtonElement>>('badgeButton')
  private readonly panel = viewChild<ElementRef<HTMLElement>>('panel')

  constructor() {
    this.appVersion.start()
  }

  protected toggle(event: MouseEvent): void {
    if (this.isOpen()) {
      this.close()
    } else {
      this.place((event.currentTarget as HTMLElement).getBoundingClientRect())
      this.isOpen.set(true)
      // The panel exists once the change detection ran: focus it for keyboard and screen reader users.
      setTimeout(() => this.panel()?.nativeElement.focus(), 0)
    }
  }

  protected close(): void {
    if (this.isOpen()) {
      this.isOpen.set(false)
      this.button()?.nativeElement.focus()
    }
  }

  @HostListener('document:keydown.escape')
  protected onEscape(): void {
    this.close()
  }

  protected reload(): void {
    this.appVersion.reload()
  }

  /** Anchors the popover next to the badge, then keeps it inside the viewport (the rail sits at the left edge). */
  private place(rect: DOMRect): void {
    const margin = 8
    const width = Math.min(300, window.innerWidth - 2 * margin)
    const variant = this.variant()
    const left = variant === 'rail' ? rect.right + margin : variant === 'topbar' ? rect.right - width : rect.left
    this.panelLeft.set(Math.max(margin, Math.min(left, window.innerWidth - width - margin)))
    const top = variant === 'rail' || variant === 'sidebar' ? rect.top : rect.bottom + margin
    this.panelTop.set(Math.max(margin, Math.min(top, window.innerHeight - 160)))
  }
}
