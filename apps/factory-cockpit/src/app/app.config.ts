import { ApplicationConfig, LOCALE_ID, provideZonelessChangeDetection } from '@angular/core'
import { provideHttpClient } from '@angular/common/http'
import { provideRouter, withComponentInputBinding } from '@angular/router'
import { OverlayContainer } from '@angular/cdk/overlay'
import { MatPaginatorIntl } from '@angular/material/paginator'
import { FrPaginatorIntl } from './core/paginator-intl.fr'
import { ShellOverlayContainer } from './core/shell-overlay-container'
import { provideDsIcons } from '@whoz-oss/design-system'
import { registerLocaleData } from '@angular/common'
import localeEn from '@angular/common/locales/en'
import { routes } from './app.routes'

registerLocaleData(localeEn)

export const appConfig: ApplicationConfig = {
  providers: [
    provideZonelessChangeDetection(),
    provideHttpClient(),
    { provide: LOCALE_ID, useValue: 'en' },
    { provide: MatPaginatorIntl, useClass: FrPaginatorIntl },
    // Overlays (dialogs, select panels, menus, tooltips) live inside <agentos-shell>, where the design tokens are.
    { provide: OverlayContainer, useClass: ShellOverlayContainer },
    provideRouter(routes, withComponentInputBinding()),
    // mat-icon renders Material Symbols Outlined, the one icon font (loaded by index.html).
    provideDsIcons(),
  ],
}
