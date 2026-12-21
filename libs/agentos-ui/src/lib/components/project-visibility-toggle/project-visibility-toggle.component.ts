import { ChangeDetectionStrategy, Component, input, output } from '@angular/core'
import type { ProjectVisibility } from '@whoz-oss/agentos-api-client'
import { CheckDirective } from '@whoz-oss/design-system'

/**
 * ProjectVisibilityToggleComponent — the switch that sets the visibility of a project (#2160). Off is PUBLIC (the
 * default), on is PRIVATE. Presentational: the host owns the value and the namespace name.
 *
 * Public means everyone in the namespace sees that the project exists, never what is in it: only its members open the
 * content. Private means only the members see that the project exists, and people join it by invitation. The hint under
 * the switch says so, and names the namespace when the host knows it.
 *
 * Used by the new project dialog and by the project settings page, so that both explain visibility the same way.
 */
@Component({
  selector: 'agentos-project-visibility-toggle',
  imports: [CheckDirective],
  templateUrl: './project-visibility-toggle.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class ProjectVisibilityToggleComponent {
  readonly visibility = input.required<ProjectVisibility>()
  /** Name of the namespace of the project, when known. Without it the hint says "this namespace". */
  readonly namespaceName = input<string | null>(null)
  /** The namespace is the personal one of the caller: its name is the local part of an email, so it is introduced. */
  readonly personal = input(false)
  readonly disabled = input(false)
  /** Id of the checkbox, so that the host and the tests find it. */
  readonly controlId = input.required<string>()

  readonly visibilityChange = output<ProjectVisibility>()

  protected onChange(event: Event): void {
    this.visibilityChange.emit((event.target as HTMLInputElement).checked ? 'PRIVATE' : 'PUBLIC')
  }
}
