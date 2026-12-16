import { ChangeDetectionStrategy, Component, computed, input } from '@angular/core'
import { AvatarComponent } from '../avatar/avatar.component'

/** One person of an avatar stack: an image when there is one, the initials otherwise. */
export interface AvatarStackPerson {
  id: string
  initials: string
  avatarUrl?: string | null
}

/**
 * Avatar stack — overlapping avatars of a group of people, capped: up to `max` people are shown, more are
 * summarised by a `+X` bubble (X = people not shown).
 *
 * Decorative: the host is hidden from assistive technologies, the consumer carries the accessible name of the group
 * (for example the `aria-label` of the row it sits in). The size comes from `--ds-avatar-stack-size`.
 *
 * @example
 * <ds-avatar-stack [people]="recipients()" />
 */
@Component({
  selector: 'ds-avatar-stack',
  imports: [AvatarComponent],
  template: `
    <span class="ds-avatar-stack">
      @for (person of shown(); track person.id) {
        <span class="ds-avatar-stack__item">
          <ds-avatar [src]="person.avatarUrl ?? null" [initials]="person.initials" />
        </span>
      }
      @if (overflow() > 0) {
        <span class="ds-avatar-stack__item ds-avatar-stack__more">+{{ overflow() }}</span>
      }
    </span>
  `,
  styleUrl: './avatar-stack.component.scss',
  host: { 'aria-hidden': 'true' },
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class AvatarStackComponent {
  /** The people of the group, in the order they are shown. */
  readonly people = input.required<readonly AvatarStackPerson[]>()
  /** Avatars shown before the `+X` bubble. */
  readonly max = input(4)

  protected readonly shown = computed(() => this.people().slice(0, this.max()))
  protected readonly overflow = computed(() => Math.max(0, this.people().length - this.max()))
}
