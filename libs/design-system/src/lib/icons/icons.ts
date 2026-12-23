import { EnvironmentProviders, inject, provideAppInitializer } from '@angular/core'
import { MatIconRegistry } from '@angular/material/icon'

/**
 * The CSS class of the one icon font of Coday: Material Symbols Outlined.
 *
 * Each app's `index.html` must load the font itself (css2 `Material+Symbols+Outlined`, with `display=block` so that a
 * ligature name is never painted as text while the font loads), and include `styles/_icons.scss` once in its global
 * stylesheet (axes: outlined, regular weight).
 */
export const DS_ICON_FONT_SET_CLASS = 'material-symbols-outlined'

/**
 * Makes every `<mat-icon>` of the app render with Material Symbols Outlined (the registry default font set).
 *
 * Raw `<span class="material-symbols-outlined">` icons need nothing more than the font. Add the class
 * `ds-icon--filled` to an icon whose filled form carries a state (a favourite); see `GUIDELINES.md`, "Icons".
 */
export function provideDsIcons(): EnvironmentProviders {
  return provideAppInitializer(() => {
    inject(MatIconRegistry).setDefaultFontSetClass(DS_ICON_FONT_SET_CLASS)
  })
}
