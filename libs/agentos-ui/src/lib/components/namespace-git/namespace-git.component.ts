import { HttpErrorResponse } from '@angular/common/http'
import { ChangeDetectionStrategy, Component, DestroyRef, OnInit, computed, inject, signal } from '@angular/core'
import { FormsModule } from '@angular/forms'
import { takeUntilDestroyed } from '@angular/core/rxjs-interop'
import { ActivatedRoute } from '@angular/router'
import {
  AuthSettingDto,
  NamespaceGit,
  NamespaceGitCheckoutStatusEnum,
  NamespaceGitControllerService,
} from '@whoz-oss/agentos-api-client'
import { ConfirmDialogComponent, DS_PAGE_KIT } from '@whoz-oss/design-system'
import { catchError, forkJoin, map, Observable, of } from 'rxjs'
import { AuthSettingConfigStateService } from '../../services/auth-setting-config-state.service'

/**
 * Auth settings usable as a Git service account over HTTPS.
 *
 * These are the **TS discriminants**, not the backend enum names: the auth-setting state service
 * normalises `authType` from the Jackson name (`BEARER_TOKEN`) to the generated union's
 * discriminant (`BearerTokenAuthSetting`) when it loads. Filtering on the backend names here
 * would silently match nothing and leave the picker empty.
 */
const GIT_CAPABLE_AUTH_TYPES = ['BearerTokenAuthSetting', 'BasicAuthAuthSetting', 'ApiKeyAuthSetting']

/** One entry of the service account picker: the value is the bare name, the label tells where it is defined. */
interface AuthSettingOption {
  value: string
  label: string
  /** Layers defining the name: `mine`, `namespace`, `platform`. */
  layers: string[]
}

/** The settings of one layer, labelled like the integration form does. */
interface AuthSettingLayer {
  label: string
  settings: AuthSettingDto[]
}

/**
 * NamespaceGitComponent — associate a namespace with a Git repository.
 *
 * Loaded at `/:namespaceId/git`. A dedicated page rather than a section of
 * `NamespaceFormComponent`, for the same reason `NamespaceMembersComponent` is one: the
 * association is orthogonal to the name/description/configPath entity form, and cannot apply to a
 * namespace that does not exist yet.
 *
 * It deliberately does not reuse the generic integration-configuration screens: the association is a
 * capability of the namespace, not a tool an agent may select, and the generic screens offer every
 * namespace configuration as agent-selectable.
 *
 * The service account is referenced by **name**, resolved like an integration's `authSettingName`
 * (user on this namespace > namespace > user > platform). The secret itself is never handled here:
 * the picker lists auth setting names and submits one. An association saved before names existed
 * carries an id: it is converted to a name when it is saved again.
 */
@Component({
  selector: 'agentos-namespace-git',
  standalone: true,
  imports: [FormsModule, ConfirmDialogComponent, DS_PAGE_KIT],
  templateUrl: './namespace-git.component.html',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class NamespaceGitComponent implements OnInit {
  private readonly route = inject(ActivatedRoute)
  private readonly gitApi = inject(NamespaceGitControllerService)
  private readonly authSettingState = inject(AuthSettingConfigStateService)
  private readonly destroyRef = inject(DestroyRef)

  readonly isLoading = signal(true)
  readonly isSaving = signal(false)
  /** Opens the confirmation dialog of the association removal. */
  readonly confirmingRemove = signal(false)
  readonly associationLoaded = signal(false)
  readonly errorMessage = signal<string | null>(null)
  readonly association = signal<NamespaceGit | null>(null)
  readonly authSettingLayers = signal<AuthSettingLayer[]>([])
  /** True when a legacy association references an id no visible layer defines. */
  readonly legacyReferenceUnresolved = signal(false)

  // Form state
  readonly repositoryUrl = signal('')
  readonly mainBranch = signal('main')
  readonly serviceAuthSettingName = signal('')
  readonly autoWorktree = signal(false)
  readonly setupCommand = signal('')
  readonly gitRootPath = signal('')
  readonly worktreesPath = signal('')

  /** Spelled as constants: a literal `{{` in a template is read as an interpolation. */
  protected readonly gitRootHint =
    'Git root of the main clone on the server: an absolute path, or one starting with {{NAMESPACE_CONFIG_PATH}} (for example {{NAMESPACE_CONFIG_PATH}}/..). It must contain a .git.'
  protected readonly worktreesPlaceholder = '<parent of the Git root>/<Git root folder name>-worktrees'
  protected readonly worktreesHint =
    'Optional. Same syntax as the Git root, outside of it. Each new root case gets its own folder here.'

  private namespaceId = ''

  readonly isAssociated = computed(() => this.association()?.associated === true)

  /** One option per name usable over HTTPS (sorted), labelled with the layers defining it. */
  readonly authSettingOptions = computed<AuthSettingOption[]>(() => {
    const layersByName = new Map<string, Set<string>>()
    for (const { label, settings } of this.authSettingLayers()) {
      for (const setting of settings) {
        if (!setting.name || !GIT_CAPABLE_AUTH_TYPES.includes(setting.authType as string)) continue
        layersByName.set(setting.name, (layersByName.get(setting.name) ?? new Set<string>()).add(label))
      }
    }
    const options = [...layersByName.entries()]
      .sort(([a], [b]) => a.localeCompare(b))
      .map(([name, layers]) => ({
        value: name,
        layers: [...layers],
        label: `${name} (${[...layers].join(', ')})`,
      }))
    const selected = this.serviceAuthSettingName()
    if (selected && !this.isLoading() && !options.some((option) => option.value === selected)) {
      options.push({ value: selected, layers: [], label: `${selected} (not found)` })
    }
    return options
  })

  /** The selected name is defined only in the caller's personal layers: nobody else would resolve it. */
  readonly selectedNameIsPersonalOnly = computed(() => {
    const selected = this.authSettingOptions().find((option) => option.value === this.serviceAuthSettingName())
    return !!selected && selected.layers.length > 0 && selected.layers.every((layer) => layer === 'mine')
  })

  readonly canSave = computed(
    () =>
      this.associationLoaded() &&
      !this.isLoading() &&
      !this.isSaving() &&
      this.repositoryUrl().trim().length > 0 &&
      this.serviceAuthSettingName().length > 0
  )

  /** Automatic worktrees are on but nothing says where the code lives: no conversation would get one. */
  readonly worktreeWithoutGitRoot = computed(() => this.autoWorktree() && this.gitRootPath().trim().length === 0)

  /**
   * What the server resolved for the saved Git root. It describes the saved configuration, so it stays
   * displayed while the field is edited; `edited` tells the template to label it as the saved state.
   */
  readonly resolvedGitRoot = computed(() => {
    const saved = this.association()
    if (!saved?.resolvedGitRootPath) return null
    return { path: saved.resolvedGitRootPath, edited: this.gitRootPath().trim() !== (saved.gitRootPath ?? '').trim() }
  })

  /**
   * The saved worktrees folder, and whether it is the default (nothing saved) rather than a saved expression.
   * `edited` is also true when the Git root changed, since the default derives from it.
   */
  readonly resolvedWorktrees = computed(() => {
    const saved = this.association()
    if (!saved?.resolvedWorktreesPath) return null
    const savedExpression = (saved.worktreesPath ?? '').trim()
    return {
      path: saved.resolvedWorktreesPath,
      isDefault: savedExpression.length === 0,
      edited:
        this.worktreesPath().trim() !== savedExpression ||
        this.gitRootPath().trim() !== (saved.gitRootPath ?? '').trim(),
    }
  })

  /** Preparation state of the managed clone, when one has been attempted. */
  readonly checkoutStatus = computed(() => this.association()?.checkoutStatus ?? null)
  protected readonly CheckoutStatus = NamespaceGitCheckoutStatusEnum

  ngOnInit(): void {
    this.namespaceId = this.route.snapshot.paramMap.get('namespaceId') ?? ''
    this.load()
  }

  retryLoad(): void {
    if (this.isLoading() || this.isSaving()) return
    this.load()
  }

  /**
   * Every layer a name can resolve from, as the integration form lists them. The namespace layer is
   * required (its failure is retryable); a failing personal or platform layer yields no names but
   * never blanks the others.
   */
  private loadAuthSettingLayers(): Observable<AuthSettingLayer[]> {
    const optional = (label: string, settings$: Observable<AuthSettingDto[]>) =>
      settings$.pipe(
        catchError(() => of([] as AuthSettingDto[])),
        map((settings) => ({ label, settings: settings ?? [] }))
      )
    return forkJoin([
      optional('mine', this.authSettingState.loadUserSettings(this.namespaceId)),
      this.authSettingState
        .loadNamespaceSettings(this.namespaceId)
        .pipe(map((settings) => ({ label: 'namespace', settings: settings ?? [] }))),
      optional('mine', this.authSettingState.loadUserSettings('global')),
      optional('platform', this.authSettingState.loadPlatformSettings()),
    ])
  }

  private load(): void {
    this.isLoading.set(true)
    this.associationLoaded.set(false)
    this.errorMessage.set(null)
    forkJoin({
      association: this.gitApi.getAssociationNamespaceGit(this.namespaceId),
      layers: this.loadAuthSettingLayers(),
    })
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: ({ association, layers }) => {
          this.authSettingLayers.set(layers)
          this.acceptAssociation(association)
          this.isLoading.set(false)
        },
        error: (error: HttpErrorResponse) => {
          console.error('Failed to load the Git repository settings', error)
          this.errorMessage.set(this.messageOf(error))
          this.isLoading.set(false)
        },
      })
  }

  /** An incomplete error response must never turn existing setup/automation into empty defaults. */
  private acceptAssociation(association: NamespaceGit): void {
    this.association.set(association)
    const complete =
      association?.associated === false ||
      (association?.associated === true &&
        typeof association.repositoryUrl === 'string' &&
        typeof association.mainBranch === 'string' &&
        (typeof association.serviceAuthSettingName === 'string' ||
          typeof association.serviceAuthSettingId === 'string') &&
        typeof association.autoWorktreeForRootCases === 'boolean' &&
        (association.setupCommand == null || typeof association.setupCommand === 'string'))
    this.associationLoaded.set(complete)
    if (complete) {
      this.applyToForm(association)
    } else {
      this.errorMessage.set('The repository settings could not be loaded completely. Retry before making changes.')
    }
  }

  private applyToForm(association: NamespaceGit): void {
    this.repositoryUrl.set(association.repositoryUrl ?? '')
    this.mainBranch.set(association.mainBranch ?? 'main')
    this.serviceAuthSettingName.set(this.nameOf(association))
    this.autoWorktree.set(association.autoWorktreeForRootCases ?? false)
    this.setupCommand.set(association.setupCommand ?? '')
    this.gitRootPath.set(association.gitRootPath ?? '')
    this.worktreesPath.set(association.worktreesPath ?? '')
  }

  /**
   * The name to preselect: the saved one, or, for a legacy association saved by id, the name of the
   * visible setting with that id (saving then converts the association to a name).
   */
  private nameOf(association: NamespaceGit): string {
    this.legacyReferenceUnresolved.set(false)
    if (association.serviceAuthSettingName) return association.serviceAuthSettingName
    const id = association.serviceAuthSettingId
    if (!id) return ''
    const legacy = this.authSettingLayers()
      .flatMap((layer) => layer.settings)
      .find((setting) => setting.id === id)
    this.legacyReferenceUnresolved.set(!legacy)
    return legacy?.name ?? ''
  }

  save(): void {
    if (!this.canSave()) return
    this.isSaving.set(true)
    this.errorMessage.set(null)

    this.gitApi
      .setAssociationNamespaceGit(this.namespaceId, {
        repositoryUrl: this.repositoryUrl().trim(),
        mainBranch: this.mainBranch().trim() || undefined,
        serviceAuthSettingName: this.serviceAuthSettingName(),
        autoWorktreeForRootCases: this.autoWorktree(),
        setupCommand: this.setupCommand().trim() || undefined,
        gitRootPath: this.gitRootPath().trim() || undefined,
        worktreesPath: this.worktreesPath().trim() || undefined,
      })
      .pipe(
        takeUntilDestroyed(this.destroyRef),
        catchError((error: HttpErrorResponse) => {
          console.error('Failed to save the Git association', error)
          // The server validates the URL scheme, the branch name and the auth reference; surface
          // its message rather than a generic one, since it says exactly what to fix.
          this.errorMessage.set(this.messageOf(error))
          this.isSaving.set(false)
          return of(null)
        })
      )
      .subscribe((association) => {
        if (association) {
          this.acceptAssociation(association)
        }
        this.isSaving.set(false)
      })
  }

  /** Asks for confirmation; the removal itself runs from {@link confirmRemove}. */
  remove(): void {
    if (!this.associationLoaded() || this.isLoading() || this.isSaving() || !this.isAssociated()) return
    this.confirmingRemove.set(true)
  }

  confirmRemove(): void {
    this.confirmingRemove.set(false)
    if (!this.associationLoaded() || this.isLoading() || this.isSaving() || !this.isAssociated()) return
    this.isSaving.set(true)

    this.gitApi
      .removeAssociationNamespaceGit(this.namespaceId)
      .pipe(
        takeUntilDestroyed(this.destroyRef),
        catchError((error: HttpErrorResponse) => {
          console.error('Failed to remove the Git association', error)
          this.errorMessage.set(this.messageOf(error))
          this.isSaving.set(false)
          return of(null)
        })
      )
      .subscribe((association) => {
        if (association) {
          this.acceptAssociation(association)
        }
        this.isSaving.set(false)
      })
  }

  private messageOf(error: HttpErrorResponse): string {
    return error.error?.message ?? error.message ?? 'Unexpected error'
  }
}
