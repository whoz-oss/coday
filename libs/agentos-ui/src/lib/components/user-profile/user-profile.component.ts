import { ChangeDetectionStrategy, Component, computed, DestroyRef, inject, OnInit, signal } from '@angular/core'
import { takeUntilDestroyed, toSignal } from '@angular/core/rxjs-interop'
import { FormControl, FormGroup, ReactiveFormsModule } from '@angular/forms'
import { RouterLink } from '@angular/router'
import { DisclosureComponent, DS_PAGE_KIT, SegmentedComponent } from '@whoz-oss/design-system'
import { PromptCacheTtl } from '@whoz-oss/agentos-api-client'
import { combineLatest, map } from 'rxjs'
import { AiProviderConfigStateService } from '../../services/ai-provider-config-state.service'
import { AuthSettingConfigStateService } from '../../services/auth-setting-config-state.service'
import { IntegrationConfigStateService } from '../../services/integration-config-state.service'
import {
  getThemeVariantDefinition,
  isModeSupported,
  isThemeVariant,
  resolveEffectiveMode,
  THEME_PORT,
  THEME_VARIANT_DEFINITIONS,
  ThemeMode,
} from '../../services/theme.service'
import { EnterKeyBehavior, FileLinkTarget, USER_PREFERENCES_PORT } from '../../services/user-preferences.service'
import { UserStateService } from '../../services/user-state.service'

interface UserGlobalEntry {
  category: 'integration' | 'aiProvider' | 'authSetting'
  id: string
  name: string
  subtitle: string
}

interface UserGlobalRecap {
  integrations: UserGlobalEntry[]
  aiProviders: UserGlobalEntry[]
  authSettings: UserGlobalEntry[]
  total: number
}

/**
 * UserProfileComponent — full-page view and edit of the current user's profile.
 *
 * Two modes in one component, toggled by isEditing():
 *   - Read mode: displays all user fields (email, externalId read-only + firstname, lastname, bio)
 *   - Edit mode: reactive form for firstname, lastname, bio, language and prompt cache
 *
 * Story 6.6 also adds a "My global user configurations" section that recaps the user's
 * user-global overrides (`namespaceId IS NULL`) for Integrations and AI Providers.
 * The section is collapsable and discreet, and each entry exposes a
 * delete action — edit navigation requires a namespace context which `/me` doesn't have, so
 * users edit overrides from the namespace pages where they were created.
 */
@Component({
  selector: 'agentos-user-profile',
  imports: [ReactiveFormsModule, DS_PAGE_KIT, SegmentedComponent, DisclosureComponent, RouterLink],
  templateUrl: './user-profile.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class UserProfileComponent implements OnInit {
  private readonly userState = inject(UserStateService)
  private readonly destroyRef = inject(DestroyRef)
  private readonly integrationState = inject(IntegrationConfigStateService)
  private readonly providerState = inject(AiProviderConfigStateService)
  private readonly authSettingState = inject(AuthSettingConfigStateService)
  private readonly themePort = inject(THEME_PORT)
  private readonly preferencesPort = inject(USER_PREFERENCES_PORT)
  protected readonly isEditing = signal(false)
  protected readonly isLoading = signal(false)
  protected readonly isSaving = signal(false)
  protected readonly isOverridesExpanded = signal(false)

  protected readonly currentUser = this.userState.currentUser

  /** Current theme mode (light / dark / system), reflected in the Appearance section. */
  protected readonly theme = this.themePort.theme
  /** Expose only the mode part of ThemeState for the appearance selector. */
  protected readonly themeMode = computed(() => this.themePort.theme().mode)
  protected readonly themeOptions: ReadonlyArray<{ value: ThemeMode; label: string }> = [
    { value: 'light', label: 'Light' },
    { value: 'dark', label: 'Dark' },
    { value: 'system', label: 'System' },
  ]

  /** Expose variant for the skin selector. */
  protected readonly themeVariant = computed(() => this.themePort.theme().variant)
  /** Skin options, derived from the variant table of the theme service. */
  protected readonly themeVariantOptions: ReadonlyArray<{ value: string; label: string; description: string }> =
    THEME_VARIANT_DEFINITIONS.map(({ id, label, description }) => ({ value: id, label, description }))
  /**
   * Whether the stored mode is one the active variant cannot render (a variant that supports a single mode). No
   * variant of the table is in that case today, so the hint it drives stays hidden; it keeps the guard visible if one
   * appears.
   */
  protected readonly modeOverridden = computed(() => !isModeSupported(this.themeVariant(), this.themeMode()))
  protected readonly activeVariantLabel = computed(() => getThemeVariantDefinition(this.themeVariant()).label)
  protected readonly activeVariantDescription = computed(
    () => getThemeVariantDefinition(this.themeVariant()).description
  )
  /** Modes of the selector; one the active variant cannot render is shown disabled. */
  protected readonly modeOptions = computed(() =>
    this.themeOptions.map((option) => ({ ...option, disabled: this.isModeDisabled(option.value) }))
  )
  /** Mode highlighted in the selector: the stored one, unless the variant cannot render it (the stored one is kept). */
  protected readonly shownMode = computed<ThemeMode>(() =>
    this.modeOverridden() ? resolveEffectiveMode(this.themeVariant(), this.themeMode(), false) : this.themeMode()
  )

  /** Current ENTER-key behavior in the chat composer, reflected in the Composer section. */
  protected readonly enterKeyBehavior = this.preferencesPort.enterKeyBehavior
  protected readonly enterKeyOptions: ReadonlyArray<{ value: EnterKeyBehavior; label: string }> = [
    { value: 'send', label: 'Send' },
    { value: 'newline', label: 'New line' },
  ]

  /** Every namespace at once in the desktop sidebar, reflected in the Sidebar section. */
  protected readonly allNamespacesInSidebar = this.preferencesPort.allNamespacesInSidebar
  protected readonly allNamespacesOptions: ReadonlyArray<{ value: boolean; label: string }> = [
    { value: false, label: 'Menu' },
    { value: true, label: 'All at once' },
  ]

  /** Technical logs visibility in the case chat, reflected in the Case chat section. */
  protected readonly showTechnical = this.preferencesPort.showTechnical
  protected readonly showTechnicalOptions: ReadonlyArray<{ value: boolean; label: string }> = [
    { value: true, label: 'Shown' },
    { value: false, label: 'Hidden' },
  ]

  /** Where the file links of the chat open, reflected in the File links section. */
  protected readonly fileLinkTarget = this.preferencesPort.fileLinkTarget
  protected readonly fileLinkTargetOptions: ReadonlyArray<{ value: FileLinkTarget; label: string }> = [
    { value: 'panel', label: 'Side panel' },
    { value: 'ide', label: 'IntelliJ' },
  ]

  /** URL template of the file links to the IDE, shown when they open there. */
  protected readonly ideUrlTemplate = this.preferencesPort.ideUrlTemplate

  /**
   * Supported language options offered in the dropdown.
   * Extend this list to add more locales — the backend accepts any valid BCP 47 tag.
   */
  protected readonly languageOptions: ReadonlyArray<{ value: string; label: string }> = [
    { value: '', label: 'No preference (English fallback)' },
    { value: 'fr', label: 'French' },
    { value: 'de', label: 'German' },
    { value: 'es', label: 'Spanish' },
    { value: 'pt', label: 'Portuguese' },
    { value: 'it', label: 'Italian' },
    { value: 'nl', label: 'Dutch' },
    { value: 'pl', label: 'Polish' },
    { value: 'ja', label: 'Japanese' },
    { value: 'zh', label: 'Chinese' },
  ]

  /**
   * Prompt cache choice. Extended only changes Claude models via Requesty (1 hour instead of 5 minutes). Anthropic
   * list prices: 5m writes 1.25x, 1h writes 2x input; reads are much cheaper (0.05x-0.1x) and refresh the TTL.
   */
  protected readonly promptCacheTtlOptions: ReadonlyArray<{ value: PromptCacheTtl; label: string }> = [
    { value: PromptCacheTtl.STANDARD, label: 'Standard' },
    { value: PromptCacheTtl.EXTENDED, label: 'Extended' },
  ]

  protected readonly form = new FormGroup({
    firstname: new FormControl<string>('', { nonNullable: true }),
    lastname: new FormControl<string>('', { nonNullable: true }),
    bio: new FormControl<string>('', { nonNullable: true }),
    preferredLanguage: new FormControl<string>('', { nonNullable: true }),
    promptCacheTtl: new FormControl<PromptCacheTtl>(PromptCacheTtl.STANDARD, { nonNullable: true }),
  })

  /** Label of the current user's prompt cache choice, for the read mode. */
  protected readonly promptCacheTtlLabel = computed(() => {
    const value = this.currentUser()?.promptCacheTtl ?? PromptCacheTtl.STANDARD
    return this.promptCacheTtlOptions.find((option) => option.value === value)?.label ?? value
  })

  /**
   * User-global recap — reads only the `namespaceId IS NULL` slice of each resource. The
   * combineLatest emits a single recap whenever any of the 3 sources updates (e.g. after a
   * delete from this view). The state services already cache via shareReplay.
   */
  protected readonly recap = toSignal(
    combineLatest([
      this.integrationState.userGlobal$,
      this.providerState.userGlobal$,
      this.authSettingState.userGlobal$,
    ]).pipe(
      map(([integrations, providers, authSettings]): UserGlobalRecap => {
        const integrationEntries = integrations.map(
          (c): UserGlobalEntry => ({
            category: 'integration',
            id: c.id ?? '',
            name: c.name,
            subtitle: c.integrationType,
          })
        )
        const providerEntries = providers.map(
          (p): UserGlobalEntry => ({
            category: 'aiProvider',
            id: p.id ?? '',
            name: p.name,
            subtitle: p.apiType,
          })
        )
        const authSettingEntries = authSettings.map(
          (s): UserGlobalEntry => ({
            category: 'authSetting',
            id: s.id ?? '',
            name: s.name,
            subtitle: s.authType,
          })
        )
        return {
          integrations: integrationEntries,
          aiProviders: providerEntries,
          authSettings: authSettingEntries,
          total: integrationEntries.length + providerEntries.length + authSettingEntries.length,
        }
      })
    ),
    {
      initialValue: {
        integrations: [],
        aiProviders: [],
        authSettings: [],
        total: 0,
      } as UserGlobalRecap,
    }
  )

  /** The recap, as the sections the template lists (empty ones left out). */
  protected readonly recapSections = computed(() => {
    const recap = this.recap()
    return [
      { title: 'Integrations', entries: recap.integrations },
      { title: 'AI Providers', entries: recap.aiProviders },
      { title: 'My global auth settings', entries: recap.authSettings },
    ].filter((section) => section.entries.length > 0)
  })

  ngOnInit(): void {
    if (this.currentUser()) {
      this.syncFormFromState()
      return
    }
    this.isLoading.set(true)
    this.userState
      .loadMe()
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: () => {
          this.syncFormFromState()
          this.isLoading.set(false)
        },
        error: () => this.isLoading.set(false),
      })
  }

  protected startEditing(): void {
    this.syncFormFromState()
    this.isEditing.set(true)
  }

  protected cancelEditing(): void {
    this.isEditing.set(false)
  }

  protected setTheme(mode: ThemeMode): void {
    this.themePort.setTheme({ variant: this.themePort.theme().variant, mode })
  }

  protected setThemeVariant(variant: string): void {
    if (!isThemeVariant(variant)) return
    this.themePort.setTheme({ variant, mode: this.themePort.theme().mode })
  }

  /** A mode is selectable when the active variant can render it. */
  protected isModeDisabled(mode: ThemeMode): boolean {
    return !isModeSupported(this.themeVariant(), mode)
  }

  protected setEnterKeyBehavior(behavior: EnterKeyBehavior): void {
    this.preferencesPort.setEnterKeyBehavior(behavior)
  }

  protected setShowTechnical(value: boolean): void {
    this.preferencesPort.setShowTechnical(value)
  }

  protected setAllNamespacesInSidebar(value: boolean): void {
    this.preferencesPort.setAllNamespacesInSidebar(value)
  }

  protected setFileLinkTarget(target: FileLinkTarget): void {
    this.preferencesPort.setFileLinkTarget(target)
  }

  protected setIdeUrlTemplate(value: string): void {
    this.preferencesPort.setIdeUrlTemplate(value)
  }

  protected save(): void {
    if (this.isSaving()) return
    this.isSaving.set(true)
    const lang = this.form.controls.preferredLanguage.value.trim()
    this.userState
      .updateMe({
        firstname: this.form.controls.firstname.value.trim() || undefined,
        lastname: this.form.controls.lastname.value.trim() || undefined,
        bio: this.form.controls.bio.value.trim() || undefined,
        preferredLanguage: lang || undefined,
        promptCacheTtl: this.form.controls.promptCacheTtl.value,
      })
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: () => {
          this.isSaving.set(false)
          this.isEditing.set(false)
        },
        error: () => this.isSaving.set(false),
      })
  }

  protected toggleOverrides(): void {
    this.isOverridesExpanded.update((v) => !v)
    this.pendingDeleteKey.set(null)
  }

  /**
   * Composite key of the entry that is currently in "armed" state (first click on
   * Delete). When non-null, the row template swaps the Delete button for
   * Confirm/Cancel. Mirrors the 2-step pattern used by the in-list items
   * ([io.whozoss.agentos.aiModel.AiModelItemComponent] etc.) so the UX is consistent
   * across the recap and the namespace-page lists.
   */
  protected readonly pendingDeleteKey = signal<string | null>(null)

  protected isPendingDelete(entry: UserGlobalEntry): boolean {
    return this.pendingDeleteKey() === this.entryKey(entry)
  }

  protected armDelete(entry: UserGlobalEntry): void {
    if (!entry.id) return
    this.pendingDeleteKey.set(this.entryKey(entry))
  }

  protected cancelDelete(): void {
    this.pendingDeleteKey.set(null)
  }

  protected confirmDelete(entry: UserGlobalEntry): void {
    if (!entry.id) return
    this.pendingDeleteKey.set(null)
    const call$ =
      entry.category === 'integration'
        ? this.integrationState.delete(entry.id, 'userGlobal')
        : entry.category === 'authSetting'
          ? this.authSettingState.delete(entry.id, 'userGlobal')
          : this.providerState.delete(entry.id, 'userGlobal')

    call$.pipe(takeUntilDestroyed(this.destroyRef)).subscribe({
      error: (err) => {
        console.error(`[UserProfile] Delete failed for ${entry.category}:${entry.id}:`, err)
      },
    })
  }

  private entryKey(entry: UserGlobalEntry): string {
    return `${entry.category}:${entry.id}`
  }

  protected trackEntry(_index: number, entry: UserGlobalEntry): string {
    return this.entryKey(entry)
  }

  private syncFormFromState(): void {
    const user = this.currentUser()
    if (!user) return
    this.form.setValue({
      firstname: user.firstname ?? '',
      lastname: user.lastname ?? '',
      bio: user.bio ?? '',
      preferredLanguage: user.preferredLanguage ?? '',
      promptCacheTtl: user.promptCacheTtl ?? PromptCacheTtl.STANDARD,
    })
  }
}
