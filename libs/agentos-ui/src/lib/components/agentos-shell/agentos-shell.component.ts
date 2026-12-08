import { Component, inject, ChangeDetectionStrategy } from '@angular/core'
import { RouterOutlet } from '@angular/router'
import { PageTitleService } from '../../services/page-title.service'
import { THEME_PORT } from '../../services/theme.service'

/**
 * AgentosShellComponent — layout shell.
 *
 * Thin wrapper, renders the router-outlet directly.
 * Initialization concerns are handled per-route (NamespaceListComponent calls init()).
 * It starts the {@link PageTitleService}, the one writer of the browser tab title.
 */
@Component({
  selector: 'agentos-shell',
  imports: [RouterOutlet],
  templateUrl: './agentos-shell.component.html',
  changeDetection: ChangeDetectionStrategy.Eager,
  styleUrl: './agentos-shell.component.scss',
})
export class AgentosShellComponent {
  constructor() {
    // Eagerly resolve the theme port so the active theme is applied as soon as the shell mounts
    // on entering /agentos. Inside the Coday client this resolves to the host's already-live
    // theme service (no flip); standalone it instantiates the lib's default.
    inject(THEME_PORT)
    // The one writer of the tab title, started once by the parent of every AgentOS route.
    inject(PageTitleService).start()
  }
}
