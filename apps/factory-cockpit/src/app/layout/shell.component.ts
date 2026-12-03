import { ChangeDetectionStrategy, Component, inject } from '@angular/core'
import { toSignal } from '@angular/core/rxjs-interop'
import { BreakpointObserver } from '@angular/cdk/layout'
import { map } from 'rxjs'
import { RouterLink, RouterLinkActive, RouterOutlet } from '@angular/router'
import { MatToolbarModule } from '@angular/material/toolbar'
import { MatSidenav, MatSidenavModule } from '@angular/material/sidenav'
import { MatButtonModule } from '@angular/material/button'
import { MatIconModule } from '@angular/material/icon'
import { MatSlideToggleModule } from '@angular/material/slide-toggle'
import { ThemePickerComponent } from '@whoz-oss/design-system'
import { FactoryStore } from '../core/factory.store'
import { ShellState } from '../core/shell-state'
import { TokensPipe, UsdPipe } from '../shared/pipes/format.pipes'

/** Below this width the navigation rail becomes an overlay drawer (aligned with the card-level 760px rules). */
export const HANDSET_QUERY = '(max-width: 760px)'

interface NavItem {
  label: string
  icon: string
  link: string
}

@Component({
  selector: 'sf-root',
  imports: [
    RouterOutlet,
    RouterLink,
    RouterLinkActive,
    MatToolbarModule,
    MatSidenavModule,
    MatButtonModule,
    MatIconModule,
    MatSlideToggleModule,
    ThemePickerComponent,
    UsdPipe,
    TokensPipe,
  ],
  templateUrl: './shell.component.html',
  styleUrl: './shell.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class ShellComponent {
  protected readonly store = inject(FactoryStore)
  protected readonly shell = inject(ShellState)
  private readonly breakpoints = inject(BreakpointObserver)

  protected readonly handset = toSignal(this.breakpoints.observe(HANDSET_QUERY).pipe(map((state) => state.matches)), {
    initialValue: false,
  })

  protected readonly nav: NavItem[] = [
    { label: 'Workstreams', icon: 'grid_view', link: '/workstreams' },
    { label: 'History', icon: 'history', link: '/history' },
    { label: 'Workflows', icon: 'account_tree', link: '/workflows' },
    { label: 'Admin', icon: 'tune', link: '/admin' },
  ]

  protected closeOnHandset(drawer: MatSidenav): void {
    if (this.handset()) {
      void drawer.close()
    }
  }
}
