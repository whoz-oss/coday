import { ChangeDetectionStrategy, Component, computed, inject, input } from '@angular/core'
import { AppVersionStateService, VERSION_UNKNOWN_LABEL } from '../../services/app-version-state.service'

/**
 * The release version of the running AgentOS, as a line of selectable text (`v3.52.0`, or `version unknown`).
 *
 * Presentational: the state service reads the version once per page load. The tooltip always carries the full text,
 * since the 56px rail can cut the line: the full version (which tells a workstream prerelease apart), or
 * `AgentOS version unknown`, or `AgentOS version` before the answer.
 */
@Component({
  selector: 'agentos-app-version',
  templateUrl: './app-version.component.html',
  styleUrl: './app-version.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class AppVersionComponent {
  private readonly state = inject(AppVersionStateService)

  /** Where the text sits in the line: under the start of the user block, or centred under the avatar of the rail. */
  readonly align = input<'start' | 'center'>('start')

  protected readonly label = this.state.label
  protected readonly tooltip = computed(() => {
    const full = this.state.fullVersion()
    if (full) return `AgentOS ${full}`
    return this.label() === VERSION_UNKNOWN_LABEL ? `AgentOS ${VERSION_UNKNOWN_LABEL}` : 'AgentOS version'
  })

  constructor() {
    this.state.load()
  }
}
