import { ChangeDetectionStrategy, Component, computed, inject } from '@angular/core'
import { MatIcon } from '@angular/material/icon'
import { ControlDirective } from '../control/control.directive'
import { IconButtonDirective } from '../icon-button/icon-button.directive'
import {
  DsThemeService,
  isThemeVariant,
  nextThemeMode,
  THEME_VARIANT_DEFINITIONS,
  ThemeMode,
} from '../../theme/theme.service'

const MODE_ICONS: Record<ThemeMode, string> = { light: 'light_mode', dark: 'dark_mode', system: 'brightness_auto' }

/**
 * DsThemePicker — the skin (Whoz OSS / Industry / Terminal) and the light / dark / system mode of the AgentOS design
 * tokens: a `select` for the skin and an icon button that cycles the mode.
 *
 * It drives DsThemeService, which shares its choice with Coday and the AgentOS UI through localStorage.
 *
 * CSS contract: the skin select is a `dsControl` (global look); --radius-pill for the mode button
 *
 * @example
 * <ds-theme-picker />
 */
@Component({
  selector: 'ds-theme-picker',
  imports: [ControlDirective, IconButtonDirective, MatIcon],
  templateUrl: './theme-picker.component.html',
  styleUrl: './theme-picker.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class ThemePickerComponent {
  protected readonly themes = inject(DsThemeService)
  protected readonly theme = this.themes.theme
  protected readonly variants = THEME_VARIANT_DEFINITIONS

  protected readonly modeIcon = computed(() => MODE_ICONS[this.theme().mode])
  protected readonly modeTitle = computed(() => {
    const mode = this.theme().mode
    return `Theme: ${mode} (click for ${nextThemeMode(mode)})`
  })

  protected onVariantChange(event: Event): void {
    const value = (event.target as HTMLSelectElement).value
    if (isThemeVariant(value)) this.themes.setVariant(value)
  }
}
