import { ChangeDetectionStrategy, Component, input } from '@angular/core'
import { CaseStatusEventStatusEnum } from '@whoz-oss/agentos-api-client'

/**
 * CaseStatusGlyphComponent — SVG glyph représentant le statut d'un case.
 *
 * Usage:
 *   <agentos-case-status-glyph [status]="caseStatus()" [size]="16" />
 *
 * Couleur : via CSS `color` sur le host (→ currentColor dans le SVG).
 * Animation : via la classe CSS `--running` ou `--pending` injectée sur le host.
 *
 * Glyphs (alignés sur la maquette) :
 *   IDLE    — cercle stroke simple
 *   RUNNING — cercle fond 25% + arc animé (rotation)
 *   PENDING — cercle stroke 50% + point central pulsant
 *   KILLED  — cercle plein + barre horizontale blanche
 *   ERROR   — cercle plein + trait vertical blanc + point blanc
 */
@Component({
  selector: 'agentos-case-status-glyph',
  templateUrl: './case-status-glyph.component.html',
  styleUrl: './case-status-glyph.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
  host: {
    '[class.is-running]': 'status() === Status.RUNNING',
    '[class.is-pending]': 'status() === Status.PENDING',
    '[class.is-error]': 'status() === Status.ERROR',
    '[class.is-killed]': 'status() === Status.KILLED',
    '[class.is-marker]': "appearance() === 'marker'",
  },
})
export class CaseStatusGlyphComponent {
  /** Statut du case — pilote le glyph et la couleur via les classes host. */
  readonly status = input.required<string>()

  /** Taille du SVG en px (défaut : 16). */
  readonly size = input<number>(16)

  /**
   * `icon` (défaut) : les glyphes pleins, pour l'en-tête du chat et le rail compact.
   * `marker` : les repères de la liste desktop des cases (anneau qui tourne, anneau d'attente qui pulse, carré « ! »,
   * anneau barré), tracés au trait et sans fond, pour tenir dans le slot de 16px avant le titre. Un IDLE n'y a pas de repère.
   */
  readonly appearance = input<'icon' | 'marker'>('icon')

  protected readonly Status = CaseStatusEventStatusEnum
}
