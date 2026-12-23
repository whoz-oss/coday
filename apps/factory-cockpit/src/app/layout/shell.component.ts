import { ChangeDetectionStrategy, Component, computed, inject } from '@angular/core'
import { toSignal } from '@angular/core/rxjs-interop'
import { BreakpointObserver } from '@angular/cdk/layout'
import { map } from 'rxjs'
import { RouterLink, RouterLinkActive, RouterOutlet } from '@angular/router'
import { MatToolbarModule } from '@angular/material/toolbar'
import { MatSidenav, MatSidenavModule } from '@angular/material/sidenav'
import { MatButtonModule } from '@angular/material/button'
import { MatDividerModule } from '@angular/material/divider'
import { MatIconModule } from '@angular/material/icon'
import { MatMenuModule } from '@angular/material/menu'
import { MatSlideToggleModule } from '@angular/material/slide-toggle'
import {
  AvatarComponent,
  DsThemeService,
  THEME_VARIANT_DEFINITIONS,
  ThemeMode,
  ThemeVariant,
} from '@whoz-oss/design-system'
import { CurrentUserState } from '../core/current-user-state.service'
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

interface ModeItem {
  id: ThemeMode
  label: string
  icon: string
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
    MatDividerModule,
    MatIconModule,
    MatMenuModule,
    MatSlideToggleModule,
    AvatarComponent,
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
  protected readonly user = inject(CurrentUserState)
  protected readonly themes = inject(DsThemeService)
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

  protected readonly variants = THEME_VARIANT_DEFINITIONS
  protected readonly modes: ReadonlyArray<ModeItem> = [
    { id: 'light', label: 'Light', icon: 'light_mode' },
    { id: 'dark', label: 'Dark', icon: 'dark_mode' },
    { id: 'system', label: 'System', icon: 'brightness_auto' },
  ]

  /** Title of the identity header and name of the trigger: the full name, else the email. */
  protected readonly displayName = computed(() => this.user.fullName() || this.user.email())
  protected readonly userMenuLabel = computed(() =>
    this.user.hasIdentity() ? `User menu, ${this.displayName()}` : 'User menu'
  )

  constructor() {
    this.user.load()
  }

  protected setMode(mode: ThemeMode): void {
    this.themes.setMode(mode)
  }

  protected setVariant(variant: ThemeVariant): void {
    this.themes.setVariant(variant)
  }

  protected closeOnHandset(drawer: MatSidenav): void {
    if (this.handset()) {
      void drawer.close()
    }
  }
}
