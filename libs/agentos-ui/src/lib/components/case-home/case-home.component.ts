import {
  afterNextRender,
  Component,
  computed,
  DestroyRef,
  effect,
  ElementRef,
  inject,
  Injector,
  input,
  OnInit,
  output,
  signal,
  untracked,
  viewChild,
  ChangeDetectionStrategy,
} from '@angular/core'
import { takeUntilDestroyed, toSignal } from '@angular/core/rxjs-interop'
import { BreakpointObserver } from '@angular/cdk/layout'
import {
  catchError,
  combineLatest,
  defer,
  filter,
  firstValueFrom,
  map,
  Observable,
  of,
  shareReplay,
  Subject,
  switchMap,
  takeUntil,
  tap,
  throwError,
  timeout,
} from 'rxjs'
import { ActivatedRoute, Router } from '@angular/router'
import {
  AddMessageRequest,
  AgentConfig,
  AiModel,
  AiProvider,
  CaseControllerService,
  CaseStatusEnum,
  CaseWorkspaceViewStatusEnum,
  IntegrationTypeControllerService,
  NamespaceGitControllerService,
  Prompt,
  ReasoningEffort,
  type Case,
  type CaseWithProject,
} from '@whoz-oss/agentos-api-client'
import { CaseStateService } from '../../services/case-state.service'
import { ProjectStateService } from '../../services/project-state.service'
import { ProjectPanelRequestService } from '../../services/project-panel-request.service'
import { BlueprintDirective, DrawerComponent, IconButtonComponent, NoticeComponent } from '@whoz-oss/design-system'
import { PromptAutocompleteComponent } from '../prompt-autocomplete/prompt-autocomplete.component'
import { AgentAutocompleteComponent } from '../agent-autocomplete/agent-autocomplete.component'
import { CaseSettingsComponent } from '../case-settings/case-settings.component'
import { EffortOption, parseEffortCommand } from '../composer-autocomplete/effort-command'
import {
  findModelChoice,
  ModelChoice,
  modelChoices,
  parseModelCommand,
  sameModel,
} from '../composer-autocomplete/model-command'
import { stripSettingsCommand } from '../composer-autocomplete/settings-command'
import { FileAutocompleteComponent } from '../file-autocomplete/file-autocomplete.component'
import {
  buildReferenceMention,
  FileSuggestion,
  mergeFileReferences,
  withoutFileReferences,
} from '../composer-autocomplete/file-mention'
import { USER_PREFERENCES_PORT } from '../../services/user-preferences.service'
import { COARSE_POINTER_QUERY, MOBILE_SHELL_QUERY } from '../../layout/layout-breakpoints'
import { ComposerStatusComponent } from '../composer-status/composer-status.component'
import { resolveComposerStatus } from '../composer-status/composer-status.utils'
import { ComposerMicControl, ComposerToolbarComponent } from '../composer-toolbar/composer-toolbar.component'
import { UnsentDraftService } from '../../services/unsent-draft.service'
import { ComposerAutocompleteService } from '../composer-autocomplete/composer-autocomplete.service'
import { ExchangeFileRef, ExchangeStateService } from '../../services/exchange-state.service'
import { ExchangeDrawerWidthService } from '../../services/exchange-drawer-width.service'
import { ExchangeReferenceToggle } from '../exchange-drawer/exchange-drawer.component'
import { ExchangeShellComponent } from '../exchange-shell/exchange-shell.component'
import { ProjectMembersPanelComponent } from '../project-members-panel/project-members-panel.component'
import {
  ComposerProjectOption,
  ComposerProjectPickerComponent,
} from '../composer-project-picker/composer-project-picker.component'
import { ProjectToolbarComponent } from '../project-toolbar/project-toolbar.component'
import { menuTargetOfProject, type ProjectMenuKey } from '../project-menu/project-menu'
import { ComposerAttachmentsComponent } from '../composer-attachments/composer-attachments.component'
import { ComposerAttachmentsService } from '../composer-attachments/composer-attachments.service'
import {
  isNamespaceTargeted,
  joinAttachmentMentions,
  joinMentionLines,
  resolveUploadScope,
} from '../composer-attachments/composer-attachments.utils'
import { CaseWorkspaceService, workspacesUnavailable } from '../../services/case-workspace.service'
import { VoiceRecorderComponent } from '../voice-recorder/voice-recorder.component'
import { VoiceRecorderService } from '../voice-recorder/voice-recorder.service'
import { VoiceCapabilityStateService } from '../../services/voice-capability-state.service'
import { AiModelStateService } from '../../services/ai-model-state.service'
import { DefaultAgentStateService } from '../../services/default-agent-state.service'
import { EffectiveSettingsStateService } from '../../services/effective-settings-state.service'
import { chatModelOptions, withEffortSupport } from '../../services/chat-model.utils'
import { ModelOption } from '../agent-config-form/model-options'
import {
  ComposerSettings,
  ComposerSettingsService,
  MessageSettings,
  toMessageSettings,
} from '../../services/composer-settings.service'

const GIT_INTEGRATION_TYPE = 'GIT'

/** The composer placeholder when no default agent is known (none would answer, or not loaded yet). */
const GENERIC_PLACEHOLDER = 'Describe your task or ask a question…'

/**
 * CaseHomeComponent — landing page for a namespace.
 *
 * Flow:
 * 1. User types a message (optionally attaching files) and presses Enter (or clicks Send)
 * 2. POST /api/cases creates the case
 * 3. Attached files are uploaded to the new case's exchange (or the namespace's, on
 *    explicit request) and referenced in the message content
 * 4. POST /api/cases/:id/messages sends the first message
 * 5. Only then does the app navigate to the case chat
 *
 * A first message can also be a voice message (mic button, when the instance can transcribe). The case does
 * not exist while recording: it is created when the recording is sent, exactly like on a text send, then the
 * recording is posted to it (the server names the case from the transcript) and the app navigates. A voice
 * message is the whole message, so the mic is off while files are staged. A failure after the case was created
 * keeps it in [pendingCaseId] like a failed upload: the next send, typed or recorded, reuses it.
 *
 * When this instance has Git workspaces and the GIT plugin, and the namespace creates a worktree
 * for every top-level case, the composer offers it unchecked: checking it creates the case with a worktree.
 *
 * The files button opens the file drawer on the namespace files (no case yet). The files checked there are kept as
 * chips ([referencedFiles], like the staged uploads) and go with the first message as a `[Files referenced: ...]`
 * line of `namespace:<path>` references, the same text as the `#` mention.
 *
 * The first message is never stored in router state to avoid re-sending on refresh.
 * The created case id is remembered in [pendingCaseId] so a failed upload/send retries
 * against the same case instead of creating a duplicate.
 */
@Component({
  selector: 'agentos-case-home',
  host: {
    // Files pasted anywhere on the home screen, not only into the textarea (see ComposerAttachmentsService).
    '(document:paste)': '!isCreating() && attachments.onDocumentPaste($event)',
  },
  imports: [
    BlueprintDirective,
    ComposerStatusComponent,
    ComposerToolbarComponent,
    DrawerComponent,
    ExchangeShellComponent,
    ProjectMembersPanelComponent,
    ProjectToolbarComponent,
    IconButtonComponent,
    NoticeComponent,
    PromptAutocompleteComponent,
    AgentAutocompleteComponent,
    CaseSettingsComponent,
    ComposerProjectPickerComponent,
    FileAutocompleteComponent,
    ComposerAttachmentsComponent,
    VoiceRecorderComponent,
  ],
  providers: [ComposerAttachmentsService, ComposerAutocompleteService, VoiceRecorderService],
  templateUrl: './case-home.component.html',
  changeDetection: ChangeDetectionStrategy.Eager,
  styleUrl: './case-home.component.scss',
})
export class CaseHomeComponent implements OnInit {
  private readonly caseApi = inject(CaseControllerService)
  private readonly workspaces = inject(CaseWorkspaceService)
  private readonly gitApi = inject(NamespaceGitControllerService)
  private readonly integrationTypeApi = inject(IntegrationTypeControllerService)
  private readonly aiModels = inject(AiModelStateService)
  private readonly defaultAgents = inject(DefaultAgentStateService)
  private readonly effectiveSettingsState = inject(EffectiveSettingsStateService)
  /** Keeps the model and effort chosen for the first message, so the chat composer of the new case shows them. */
  private readonly composerChoices = inject(ComposerSettingsService)
  private readonly router = inject(Router)
  private readonly route = inject(ActivatedRoute)
  private readonly caseState = inject(CaseStateService)
  private readonly projectState = inject(ProjectStateService)
  private readonly projectPanelRequest = inject(ProjectPanelRequestService)
  private readonly destroyRef = inject(DestroyRef)
  private readonly injector = inject(Injector)
  protected readonly preferences = inject(USER_PREFERENCES_PORT)
  /** Nom du namespace actif — passé par CaseShellComponent */
  readonly namespaceName = input<string | null>(null)
  private readonly exchangeState = inject(ExchangeStateService)

  /** Files staged on the first message (component-scoped instance, see providers). */
  protected readonly attachments = inject(ComposerAttachmentsService)
  protected readonly autocomplete = inject(ComposerAutocompleteService)
  /** Voice messages: the recorder is component-scoped (microphone released with the host), the capability is app-wide. */
  protected readonly voice = inject(VoiceRecorderService)
  protected readonly voiceCapability = inject(VoiceCapabilityStateService)

  private readonly composerInput = viewChild<ElementRef<HTMLTextAreaElement>>('composerInput')
  private readonly promptAutocompleteRef = viewChild(PromptAutocompleteComponent)
  private readonly agentAutocompleteRef = viewChild(AgentAutocompleteComponent)
  private readonly fileAutocompleteRef = viewChild(FileAutocompleteComponent)
  private readonly settings = viewChild(CaseSettingsComponent)
  // The pickers live in the shared settings component: the autocomplete service drives them from here.
  private readonly effortAutocompleteRef = computed(() => this.settings()?.effortPicker())
  private readonly modelAutocompleteRef = computed(() => this.settings()?.modelPicker())

  protected namespaceId = this.route.snapshot.queryParams['ns'] as string
  /** [namespaceId] as a signal, for what follows it (the effective settings of the chip). */
  protected readonly namespaceIdSignal = signal(this.namespaceId)
  protected readonly parentCaseId = signal<string | null>(this.route.snapshot.queryParams['parentCase'] ?? null)
  /** The project the new case is created in (`?project=`), null for a namespace-level case. */
  protected readonly projectId = signal<string | null>(this.route.snapshot.queryParams['project'] ?? null)
  protected readonly projectName = computed(() => {
    const id = this.projectId()
    return id ? (this.projectState.projects().find((project) => project.id === id)?.name ?? null) : null
  })
  /**
   * The project the new case is created in, chosen in the footer of the composer (#2158): the one of the URL to begin
   * with, then whatever the user picks, null for the namespace. Local to the composer: changing it never navigates, the
   * page header still describes the project of the URL. Read once when the case is created, like the namespace.
   */
  protected readonly targetProjectId = signal<string | null>(this.projectId())
  /**
   * The projects the caller may create a case in: those of the namespace listed, that they can read, not archived, and
   * where they are a member or an admin (a namespace admin is ADMIN on every one). A guest reads no namespace, so no
   * list is loaded for them and none is offered.
   */
  protected readonly projectOptions = computed<ComposerProjectOption[]>(() => {
    if (this.projectState.listedNamespaceId() !== this.namespaceIdSignal()) return []
    return this.projectState
      .projects()
      .filter(
        (project) =>
          project.accessible === true &&
          project.archived !== true &&
          (project.role === 'ADMIN' || project.role === 'MEMBER')
      )
      .map((project) => ({ id: project.id, name: project.name }))
  })
  /** Name of the target project when it is not among the options (the page of an archived project). */
  protected readonly targetProjectName = computed(() => {
    const target = this.targetProjectId()
    if (target === null) return null
    const option = this.projectOptions().find((candidate) => candidate.id === target)
    if (option) return option.name
    return target === this.projectId() ? (this.projectName() ?? this.selectedProjectName()) : null
  })
  /** A sub-case takes the project of its parent: nothing to choose then. */
  protected readonly showProjectPicker = computed(
    () => this.parentCaseId() === null && (this.projectOptions().length > 0 || this.targetProjectId() !== null)
  )

  /** The project picked in the footer (null: none, the case is created in the namespace). Frozen once a case exists. */
  protected onTargetProjectChange(id: string | null): void {
    if (!this.canChangeSettings()) return
    this.targetProjectId.set(id)
  }
  /**
   * True when the project in view is loaded and the caller cannot contribute to it: a guest reads and posts in the
   * cases of the project, never starts one. Unknown (not loaded, hidden) is not read-only: the server decides.
   */
  protected readonly readOnlyProject = computed(() => {
    const selected = this.projectState.selectedProject()
    return this.projectId() !== null && selected !== null && selected.id === this.projectId() && !selected.canContribute
  })

  /**
   * The bar of a case on the landing page of a project (#2121): a project in view and no parent case. A sub-case composer
   * keeps today's page, and so does the namespace-level landing page.
   */
  protected readonly showProjectToolbar = computed(() => this.projectId() !== null && this.parentCaseId() === null)

  /** The project in view as loaded, only once it is the one of the URL: a switch must not show the previous one. */
  private readonly loadedProject = computed(() => {
    const selected = this.projectState.selectedProject()
    return selected !== null && selected.id === this.projectId() ? selected : null
  })

  /** Name of the project from its own record, for when the namespace list has not (or will not) name it. */
  protected readonly selectedProjectName = computed(() => this.loadedProject()?.name ?? null)

  /** The members of the project in view, those of the URL only (never the ones of the previous project). */
  protected readonly projectMembers = computed(() => (this.loadedProject() ? this.projectState.selectedMembers() : []))

  /** Whether the caller administers the project: the members panel then lets them edit the roster. */
  protected readonly canManageProject = computed(() => this.loadedProject()?.canAdminister === true)

  /** What the caller may do with the project in view, for the star and the menu of its bar; null until it is loaded. */
  protected readonly projectMenuTarget = computed(() => {
    const project = this.loadedProject()
    return project ? menuTargetOfProject(project) : null
  })

  /** Whether the shell is in its phone layout: the bar then shows its title and its menu only. */
  protected readonly isPhone = toSignal(
    inject(BreakpointObserver)
      .observe(MOBILE_SHELL_QUERY)
      .pipe(map((state) => state.matches)),
    { initialValue: false }
  )

  /**
   * An entry of the menu of the project bar, or its star, for the shell to carry out: it owns the project state, the link
   * and the delete confirmation. Members and Files open here, in the drawer of this page.
   */
  readonly projectActionRequested = output<{ projectId: string; key: ProjectMenuKey }>()

  protected onProjectMenu(key: ProjectMenuKey): void {
    const id = this.projectId()
    if (key === 'members') this.openProjectMembers()
    else if (key === 'files') this.openProjectFiles()
    else if (id) this.projectActionRequested.emit({ projectId: id, key })
  }

  protected openProjectFiles(): void {
    this.drawerPanel.set('files')
    this.filesOpen.set(true)
  }

  protected openProjectMembers(): void {
    this.drawerPanel.set('members')
    this.filesOpen.set(true)
  }

  /** The roster of the project was changed in the panel: reload the project and its members (avatars, rights). */
  protected onProjectMembersSaved(): void {
    this.projectState.refreshSelected()
  }
  protected readonly parentCaseTitle = computed(() => {
    const parentId = this.parentCaseId()
    return parentId ? this.caseState.cases().find((c) => c.id === parentId)?.title || parentId : null
  })
  private creationContext = 0
  private readonly creationChanged = new Subject<void>()

  protected readonly inputValue = signal('')
  /** Right-side file drawer (namespace files only: there is no case yet). */
  protected readonly filesOpen = signal(false)
  /** What the right drawer shows: the files, or (landing page of a project) the members of the project. */
  protected readonly drawerPanel = signal<'files' | 'members'>('files')
  /** Width of the right drawer, resizable and shared with the case chat. */
  protected readonly drawerWidth = inject(ExchangeDrawerWidthService)
  /** Exchange files picked in the drawer: shown as chips, referenced (never uploaded) by the first message. */
  protected readonly referencedFiles = signal<ExchangeFileRef[]>([])
  protected readonly isCreating = signal(false)
  protected readonly submitError = signal('')
  /** Whether the primary pointer is a finger (COARSE_POINTER_QUERY): no key hints in the composer status line. */
  protected readonly isTouch = toSignal(
    inject(BreakpointObserver)
      .observe(COARSE_POINTER_QUERY)
      .pipe(map((state) => state.matches)),
    { initialValue: false }
  )

  /** Case created by a previous failed submit — reused on retry, never duplicated. */
  protected readonly pendingCaseId = signal<string | null>(null)

  /** Offered with Git workspaces and the GIT plugin, where the namespace gives every top-level case a worktree. */
  protected readonly worktreeOffered = signal(false)
  /** True once the creator opts in to the worktree the namespace can give the new case. Unchecked by default. */
  protected readonly worktree = signal(false)
  private readonly worktreeNamespace = new Subject<string>()

  /** The chat models the first message can run on, for the namespace in use (empty until loaded, or on failure). */
  protected readonly modelOptions = signal<ModelOption[]>([])
  /** The model chosen for the new case, held here until it is created; null keeps each agent's own model. */
  protected readonly modelName = signal<string | null>(null)
  /** The reasoning effort chosen for the new case, held here until it is created; null keeps the models' own. */
  protected readonly reasoningEffort = signal<ReasoningEffort | null>(null)
  private readonly modelNamespace = new Subject<string>()
  /** The models of the namespace were read (and found): only then can a chosen model be checked against them. */
  private readonly modelsLoaded = signal(false)
  /**
   * The model and the effort the first message will run with, as the server resolves them for the default agent
   * with what is chosen here (null while unknown). An `@mention` typed in the first message is not followed: the
   * chip shows the settings of the namespace default agent.
   */
  protected readonly effectiveSettings = this.effectiveSettingsState.follow(
    computed(() => ({
      namespaceId: this.namespaceIdSignal(),
      ...this.chosenSettings(),
    }))
  )
  /** The models of the namespace as loaded, and the providers they run on: what tells whether the effort applies. */
  private readonly aiModelList = signal<AiModel[]>([])
  private readonly modelProviders = signal<AiProvider[]>([])
  private readonly modelChoiceList = computed(() =>
    withEffortSupport(modelChoices(this.modelOptions()), this.aiModelList(), this.modelProviders())
  )
  /** The agent a message without `@mention` reaches in the new case, as the server resolves it; null when unknown. */
  protected readonly defaultAgentName = signal<string | null>(null)
  private readonly defaultAgentNamespace = new Subject<string>()
  /** Says who answers when the server knows one, so a user working across namespaces is reminded. */
  protected readonly placeholder = computed(() => {
    const agent = this.defaultAgentName()
    return agent ? `${agent} will answer. Type @ to address another agent…` : GENERIC_PLACEHOLDER
  })
  /**
   * Git workspaces are on and the GIT plugin is loaded, which the integration type catalogue shows.
   * A failure is not kept: the next namespace asks again.
   */
  private readonly gitWorkspaces$ = combineLatest([
    this.workspaces.enabled$,
    defer(() => this.integrationTypeApi.listTypesIntegrationType()).pipe(
      map((types) => types.some((type) => type.type === GIT_INTEGRATION_TYPE))
    ),
  ]).pipe(
    map(([enabled, gitPlugin]) => enabled && gitPlugin),
    shareReplay({ bufferSize: 1, refCount: false })
  )

  /** The async submit chain must stop touching state or navigating once the view is gone. */
  private destroyed = false
  /** The namespace the default agent was last asked for: a parent switch in the same namespace asks nothing. */
  private defaultAgentNamespaceId: string | null = null

  /** True when the message text targets the namespace exchange (previewed on the chips). */
  protected readonly namespaceTargeted = computed(() =>
    isNamespaceTargeted(this.inputValue(), this.exchangeState.canWriteNamespace())
  )

  ngOnInit(): void {
    this.voiceCapability.load()
    // Namespace-only exchange init: no case exists yet, but canWriteNamespace() gating
    // (namespace-intent badge and upload target) needs the namespace manifest.
    this.exchangeState.initializeForNamespace(this.namespaceId)
    this.worktreeNamespace.next(this.namespaceId)
    this.modelNamespace.next(this.namespaceId)
    this.defaultAgentNamespace.next(this.namespaceId)

    // The composer is reused when switching namespaces or the parent of a new sub-case.
    this.route.queryParams.pipe(takeUntilDestroyed(this.destroyRef)).subscribe((params) => {
      const newNs = params['ns'] as string
      const newParent = (params['parentCase'] as string) || null
      const newProject = (params['project'] as string) || null
      if (
        newNs &&
        (newNs !== this.namespaceId || newParent !== this.parentCaseId() || newProject !== this.projectId())
      ) {
        this.creationContext++
        this.creationChanged.next()
        this.voice.reset()
        this.namespaceId = newNs
        this.namespaceIdSignal.set(newNs)
        this.parentCaseId.set(newParent)
        this.projectId.set(newProject)
        this.targetProjectId.set(newProject)
        this.autocomplete.init(newNs)
        this.autocomplete.reset()
        this.inputValue.set('')
        this.attachments.reset()
        this.referencedFiles.set([])
        this.pendingCaseId.set(null)
        this.submitError.set('')
        this.isCreating.set(false)
        this.exchangeState.initializeForNamespace(newNs)
        this.worktreeOffered.set(false)
        this.worktreeNamespace.next(newNs)
        this.modelName.set(null)
        this.reasoningEffort.set(null)
        this.modelOptions.set([])
        this.modelsLoaded.set(false)
        this.aiModelList.set([])
        this.modelProviders.set([])
        this.modelNamespace.next(newNs)
        if (newNs !== this.defaultAgentNamespaceId) {
          this.defaultAgentName.set(null)
          this.defaultAgentNamespace.next(newNs)
        }
      }
    })
  }

  constructor() {
    this.destroyRef.onDestroy(() => (this.destroyed = true))
    // Members or Files picked in the menu of a project of the tree (#2160): the panel opens once this page shows that
    // project. A request for another project waits for the navigation to land; one this page cannot show (no project
    // bar, e.g. a sub-case composer) is left alone.
    effect(() => {
      const request = this.projectPanelRequest.pending()
      if (!request || request.projectId !== this.projectId() || !this.showProjectToolbar()) return
      untracked(() => {
        if (request.panel === 'members') this.openProjectMembers()
        else this.openProjectFiles()
        this.projectPanelRequest.clear()
      })
    })
    // A typed prompt that was not sent is asked about before leaving (submit clears it before navigating).
    inject(UnsentDraftService).register(
      computed(() => !!this.inputValue().trim()),
      this.destroyRef
    )
    this.autocomplete.init(this.namespaceId)
    // The model and the effort are held here until the case is created: they can be changed while nothing is
    // being created and no case exists yet (a failed send keeps the case, and so its settings).
    this.autocomplete.enableEffortCommand(() => this.canChangeSettings())
    this.autocomplete.enableModelCommand(
      () => this.canChangeSettings(),
      () => this.modelChoiceList()
    )
    // No case yet: `#` lists the namespace exchange only.
    this.autocomplete.enableFileMentions(() => ({ namespaceId: this.namespaceId, caseId: null }))

    // The models of the namespace, for the optional model of the new case. A namespace switch drops the answer
    // still pending for the previous one; a failed read leaves the select with its single "Agent default" entry.
    this.modelNamespace
      .pipe(
        switchMap((namespaceId) =>
          this.aiModels.listAvailable(namespaceId).pipe(
            tap((models) => {
              this.aiModelList.set(models)
              this.modelOptions.set(chatModelOptions(models))
              this.modelsLoaded.set(models.length > 0)
            }),
            // The providers only tell whether the effort applies: the list is usable before they are known.
            switchMap((models) => this.aiModels.listProvidersOf(models))
          )
        ),
        takeUntilDestroyed(this.destroyRef)
      )
      .subscribe((providers) => this.modelProviders.set(providers))

    // The default agent of the namespace, for the placeholder. A namespace switch drops the answer still pending
    // for the previous one, so the placeholder never names the agent of another namespace.
    this.defaultAgentNamespace
      .pipe(
        switchMap((namespaceId) => {
          this.defaultAgentNamespaceId = namespaceId
          return this.defaultAgents.resolve(namespaceId)
        }),
        takeUntilDestroyed(this.destroyRef)
      )
      .subscribe((agentName) => this.defaultAgentName.set(agentName))

    // A namespace switch drops the answer still pending for the previous one. A sub-case shares its
    // root's worktree, so its composer asks nothing.
    this.worktreeNamespace
      .pipe(
        switchMap((namespaceId) =>
          this.parentCaseId()
            ? of(null)
            : this.gitWorkspaces$.pipe(
                switchMap((available) => (available ? this.gitApi.getAssociationNamespaceGit(namespaceId) : of(null))),
                // Nothing readable offers nothing: the composer stays as it is without Git.
                catchError(() => of(null))
              )
        ),
        takeUntilDestroyed(this.destroyRef)
      )
      .subscribe((association) => {
        // Only an associated namespace creates worktrees; an unusable association reports false.
        this.worktreeOffered.set(association?.autoWorktreeForRootCases === true)
        this.worktree.set(false)
      })

    // Track both the value and the view query. This covers programmatic writes
    // (autocomplete, namespace reset, and post-submit clear) once the textarea exists.
    effect(() => {
      this.inputValue()
      const input = this.composerInput()?.nativeElement
      if (!input) return
      queueMicrotask(() => this.resizeComposer(input))
    })

    afterNextRender(() => {
      const input = this.composerInput()?.nativeElement
      input?.focus()
      this.resizeComposer(input)
    })
  }

  protected get canSend(): boolean {
    return (
      (!!this.inputValue().trim() || this.attachments.hasAttachments() || this.referencedFiles().length > 0) &&
      !this.isCreating() &&
      !this.voice.isBusy()
    )
  }

  /** Files can be staged (picker + drop) while nothing is being created and no recording is under way. */
  protected get canStageFiles(): boolean {
    return !this.isCreating() && !this.voice.isBusy()
  }

  /**
   * The mic is usable where sending is, and while neither a file is staged nor a text typed: the recording is the
   * whole message, and the home composer is left for the case chat on success, which would drop a draft silently.
   */
  protected get canRecord(): boolean {
    return (
      !this.isCreating() &&
      !this.inputValue().trim() &&
      !this.attachments.hasAttachments() &&
      this.referencedFiles().length === 0 &&
      !this.attachments.isUploading() &&
      !this.voice.isBusy()
    )
  }

  /**
   * Asks for the microphone, then records until the user sends or cancels (or the length limit sends). The case is
   * created when the recording is sent, never before: a cancelled recording leaves nothing behind.
   */
  protected startRecording(): void {
    if (!this.canRecord) return
    // Switching namespace or parent abandons this recording, like a submit.
    const namespaceId = this.namespaceId
    const parentCaseId = this.parentCaseId()
    const projectId = this.targetProjectId()
    const creationContext = this.creationContext
    let caseId = ''
    // What is chosen when the recording is sent is what the case chat keeps, like for a typed first message.
    let chosen: ComposerSettings = { modelName: null, reasoningEffort: null }
    this.submitError.set('')
    void this.voice.start(
      async () => {
        let created: string | null
        try {
          created = await firstValueFrom(this.ensureCase$(namespaceId, parentCaseId, projectId, creationContext))
        } catch (err) {
          console.error('[CaseHome] Failed to create case for the voice message', err)
          // Shown in the recording bar, with the message the text flow would show.
          throw new Error(this.errorMessage(err))
        }
        // Abandoned: the recorder was reset by the switch and ignores this.
        if (created === null) throw new Error('Voice message abandoned')
        caseId = created
        chosen = this.chosenSettings()
        return created
      },
      {
        // The choice made here travels with the recording, read when it is sent.
        messageSettings: () => this.messageSettings(),
        onSending: () => this.isCreating.set(true),
        onSendFailed: () => {
          if (!this.abandoned(creationContext)) this.isCreating.set(false)
        },
        onSent: () => {
          if (this.abandoned(creationContext)) return
          this.composerChoices.save(caseId, chosen)
          this.pendingCaseId.set(null)
          this.router.navigate(['/agentos/home'], {
            queryParams: this.caseQueryParams(namespaceId, caseId, projectId),
          })
          this.isCreating.set(false)
        },
      }
    )
  }

  protected sendRecording(): void {
    void this.voice.stopAndSend()
  }

  protected cancelRecording(): void {
    this.voice.cancel()
    // The recording bar leaves: the textarea is shown again, sized to its content, and takes the focus back.
    afterNextRender(
      () => {
        const input = this.composerInput()?.nativeElement
        input?.focus()
        this.resizeComposer(input)
      },
      { injector: this.injector }
    )
  }

  /** The send button of the footer: while recording it sends the recording, otherwise the typed message. */
  protected onSendClick(): void {
    if (this.voice.isRecording()) {
      this.sendRecording()
    } else {
      void this.submit()
    }
  }

  /** The mic of the toolbar: Cancel while recording, Record when the instance can transcribe, else absent. */
  protected readonly micControl = computed<ComposerMicControl | null>(() => {
    if (this.voice.isRecording()) return 'cancel'
    return this.voiceCapability.available() ? 'record' : null
  })

  protected onMicAction(): void {
    if (this.voice.isRecording()) this.cancelRecording()
    else this.startRecording()
  }

  /** The single state and hint above the composer: a failed first message (with Retry), or the recording. */
  protected readonly composerStatus = computed(() => {
    const error = this.submitError()
    return resolveComposerStatus({
      error: error ? { text: error, retryable: true } : null,
      recording: this.voice.isRecording() ? { elapsedMs: this.voice.elapsedMs() } : null,
      touch: this.isTouch(),
      enterKeyBehavior: this.preferences.enterKeyBehavior(),
    })
  })

  /** A recording can be sent as soon as it runs; the typed message follows the usual rules. */
  protected get canSendNow(): boolean {
    return this.voice.isRecording() || this.canSend
  }

  /** The key that sends, for the recording hint: the Enter preference decides whether it needs Ctrl/Cmd. */
  protected get sendKeyLabel(): string {
    return this.preferences.enterKeyBehavior() === 'newline' ? 'Ctrl/Cmd+Enter' : 'Enter'
  }

  /**
   * Keys of the recording bar (the textarea is hidden while recording, so it cannot read them): Enter sends the
   * recording under the same preference as a typed message, Escape discards it. A key held down, or pressed again
   * once the recording is on its way (the length limit may have sent it), does nothing.
   */
  protected onRecordingKeydown(event: KeyboardEvent): void {
    if (!this.voice.isRecording()) return
    if (event.key === 'Escape') {
      event.preventDefault()
      this.cancelRecording()
    } else if (this.preferences.shouldSend(event)) {
      event.preventDefault()
      if (!event.repeat) this.sendRecording()
    }
  }

  protected onInput(event: Event): void {
    const input = event.target as HTMLTextAreaElement
    this.autocomplete.onInput(input.value, this.inputValue)
    // `input` fires after the browser updates the DOM value, so scrollHeight is current.
    this.resizeComposer(input)
  }

  /** Size to the complete content height; programmatic changes are handled by the effect above. */
  private resizeComposer(input?: HTMLTextAreaElement): void {
    if (!input) return

    input.style.height = 'auto'
    input.style.height = `${input.scrollHeight}px`
  }

  /**
   * A file was checked or unchecked in the drawer, whose checkboxes mirror [referencedFiles]: the chip follows.
   * The focus stays where it is, the drawer remains open for the next file.
   */
  protected onReferenceToggled(change: ExchangeReferenceToggle): void {
    if (change.referenced) {
      this.referencedFiles.update((current) => mergeFileReferences(current, [change.ref]))
    } else {
      this.removeReference(change.ref)
    }
  }

  protected removeReference(ref: ExchangeFileRef): void {
    this.referencedFiles.update((current) => withoutFileReferences(current, [ref]))
  }

  protected onWorktreeChange(event: Event): void {
    this.worktree.set((event.target as HTMLInputElement).checked)
  }

  /** The model and the effort are read once, when the case is created: they stay put once it exists. */
  protected canChangeSettings(): boolean {
    return !this.isCreating() && !this.pendingCaseId()
  }

  /** Hold the effort picked after /effort (or with the chip) for the case to create, and remove the command only. */
  protected onEffortSelected(option: EffortOption): void {
    this.autocomplete.effortSuggestions.set([])
    if (!this.canChangeSettings()) return
    this.reasoningEffort.set(option.effort)
    this.removeSettingsCommand()
  }

  /** Hold the model picked after /model (null = each agent's own) for the case to create, and remove the command. */
  protected onModelSelected(choice: ModelChoice): void {
    this.autocomplete.modelSuggestions.set([])
    if (!this.canChangeSettings()) return
    this.modelName.set(choice.model)
    this.removeSettingsCommand()
  }

  /**
   * A choice made from the chip leaves the composer alone: its text, its cursor, the attachments. Only a typed
   * `/model` or `/effort` command is removed, and the textarea is touched only when the text really changes.
   */
  private removeSettingsCommand(): void {
    const current = this.inputValue()
    const next = stripSettingsCommand(current)
    if (next === current) return
    this.inputValue.set(next)
    const input = this.composerInput()?.nativeElement
    if (input) {
      input.value = next
      this.resizeComposer(input)
    }
  }

  protected onKeydown(event: KeyboardEvent): void {
    const consumed = this.autocomplete.onKeydown(
      event,
      this.promptAutocompleteRef,
      this.agentAutocompleteRef,
      this.effortAutocompleteRef,
      this.fileAutocompleteRef,
      this.modelAutocompleteRef
    )
    if (consumed) return
    if (this.preferences.shouldSend(event)) {
      event.preventDefault()
      this.submit()
    }
  }

  protected onPromptSelected(prompt: Prompt): void {
    this.autocomplete.onPromptSelected(prompt, this.promptAutocompleteRef, this.composerInput, this.inputValue)
  }

  protected onAgentSelected(agent: AgentConfig): void {
    this.autocomplete.onAgentSelected(agent, this.agentAutocompleteRef, this.composerInput, this.inputValue)
  }

  protected closeSlashAutocomplete(): void {
    this.autocomplete.slashSuggestions.set([])
  }

  protected onFileSelected(file: FileSuggestion): void {
    this.autocomplete.onFileSelected(file, this.fileAutocompleteRef, this.composerInput, this.inputValue)
  }

  protected closeFileAutocomplete(): void {
    this.autocomplete.closeFileSuggestions()
  }

  protected closeAtAutocomplete(): void {
    this.autocomplete.atSuggestions.set([])
  }

  protected returnToParent(): void {
    this.router.navigate(['/agentos/home'], {
      queryParams: this.caseQueryParams(this.namespaceId, this.parentCaseId() as string),
    })
  }

  /** Query params that open a case, in the project it was created in (by default the one the composer is in). */
  private caseQueryParams(
    namespaceId: string,
    caseId: string,
    project: string | null = this.projectId()
  ): Record<string, string> {
    return { ns: namespaceId, ...(project ? { project } : {}), case: caseId }
  }

  // NOTE: this file exceeds the ~200-line guideline. The submit orchestration is kept
  // inline for now: extracting a shared case-creation/composer service (which should also
  // deduplicate the slash-autocomplete logic copied from case-chat) is follow-up work.
  protected async submit(): Promise<void> {
    if (!this.canSend) return
    const firstMessage = this.inputValue().trim()
    // A typed "/effort <level>" or "/model <name>" is a command for the case to create, never a message: it sets
    // the held value and creates nothing. An unknown or missing level or name reopens the picker.
    const effortCommand = parseEffortCommand(firstMessage)
    if (effortCommand !== undefined) {
      if (effortCommand) {
        this.onEffortSelected(effortCommand)
      } else {
        this.autocomplete.showEffortLevels()
      }
      return
    }
    const modelCommand = parseModelCommand(firstMessage)
    if (modelCommand !== undefined) {
      const choice = modelCommand === null ? undefined : findModelChoice(this.modelChoiceList(), modelCommand)
      if (choice) {
        this.onModelSelected(choice)
      } else {
        this.autocomplete.showModelChoices()
      }
      return
    }
    // Files picked while the case is being created are not part of this message: only these are sent and dropped.
    const references = this.referencedFiles()
    // Switching namespace or parent abandons this submit, even if the user switches back.
    const namespaceId = this.namespaceId
    const parentCaseId = this.parentCaseId()
    // The project chosen in the footer, captured like the namespace: a later change cannot move a retry elsewhere.
    const projectId = this.targetProjectId()
    const creationContext = this.creationContext
    this.submitError.set('')
    this.isCreating.set(true)

    try {
      // Step 1: create the case — once (see ensureCase$).
      const caseId = await firstValueFrom(this.ensureCase$(namespaceId, parentCaseId, projectId, creationContext))
      if (caseId === null) return

      // Keep the same case and local attachments on retry; never fill the worktree before Git does.
      if (this.attachments.hasAttachments()) {
        const state = await firstValueFrom(
          this.workspaces.watch(caseId).pipe(
            filter(
              ({ view }) =>
                !view?.equipped ||
                (view.status !== CaseWorkspaceViewStatusEnum.REQUESTED &&
                  view.status !== CaseWorkspaceViewStatusEnum.PREPARING)
            ),
            timeout({
              first: 120_000,
              with: () =>
                throwError(
                  () =>
                    new Error(
                      'Workspace preparation is still in progress. Your message and attachments are saved here. Retry shortly to continue with the same case.'
                    )
                ),
            }),
            takeUntil(this.creationChanged),
            takeUntilDestroyed(this.destroyRef)
          )
        )
        // Without Git workspaces on this instance there is nothing to wait for.
        const unready = !state.view || (state.view.equipped && state.view.status !== CaseWorkspaceViewStatusEnum.READY)
        if (!workspacesUnavailable(state) && unready) {
          throw new Error(state.view?.failureReason || 'Workspace is not ready. Retry this submission shortly.')
        }
        if (this.abandoned(creationContext)) return
      }

      // Step 2: upload the attachments to the fresh case (or the namespace on explicit
      // request) and reference them in the message content.
      let content = firstMessage
      const mentions: string[] = []
      if (this.attachments.hasAttachments()) {
        this.exchangeState.initializeForCase(namespaceId, caseId)
        const scope = resolveUploadScope(firstMessage, this.exchangeState.canWriteNamespace())
        const mention = await this.attachments.uploadAllAndBuildMention(scope)
        if (mention === null || this.abandoned(creationContext)) {
          // Partial failure (or an abandoned submit): stay on home with the failed chips
          // and the intact text; a retry reuses the created case and skips the files
          // already uploaded.
          return
        }
        mentions.push(mention)
      }
      const referenceMention = buildReferenceMention(references)
      if (referenceMention) mentions.push(referenceMention)
      if (mentions.length > 0) {
        content = joinAttachmentMentions(content, joinMentionLines(mentions))
      }

      // Step 3: send the first message before navigating. The model and effort chosen here travel with it: they are
      // not set on the case (#2142), and the case chat shows them from the choice kept below.
      const firstBody: AddMessageRequest & MessageSettings = { content, ...this.messageSettings() }
      const chosen = this.chosenSettings()
      await firstValueFrom(this.caseApi.addMessageCase(caseId, firstBody))
      if (this.abandoned(creationContext)) return
      this.composerChoices.save(caseId, chosen)

      // Step 4: navigate — no firstMessage in state, the message is already posted.
      this.attachments.reset()
      this.referencedFiles.update((current) => withoutFileReferences(current, references))
      this.inputValue.set('')
      this.pendingCaseId.set(null)
      this.router.navigate(['/agentos/home'], { queryParams: this.caseQueryParams(namespaceId, caseId, projectId) })
    } catch (err) {
      if (this.abandoned(creationContext)) return
      console.error('[CaseHome] Failed to create case or send first message', err)
      this.submitError.set(this.errorMessage(err))
    } finally {
      if (!this.abandoned(creationContext)) this.isCreating.set(false)
    }
  }

  /**
   * The case the first message goes to: the one a previous failed attempt created (pendingCaseId), else a new one,
   * so a retry never creates a duplicate. Emits null when the composer moved on (namespace or parent switch,
   * destroyed) meanwhile: the caller stops, and nothing was added to the case list.
   *
   * An Observable rather than an async function so that, as in the text flow before it was shared, nothing is
   * awaited beyond the creation request itself.
   */
  private ensureCase$(
    namespaceId: string,
    parentCaseId: string | null,
    projectId: string | null,
    creationContext: number
  ): Observable<string | null> {
    return defer(() => {
      const pending = this.pendingCaseId()
      if (pending) return of(pending)
      const body: CaseWithProject = {
        namespaceId,
        ...(parentCaseId ? { parentCaseId } : {}),
        // A case of a project is created in it; a sub-case takes the project of its parent on the server.
        ...(projectId && !parentCaseId ? { projectId } : {}),
        // When the box is offered for a top-level case, the creator's explicit choice is sent (true or false).
        // Nothing is sent otherwise: the backend rejects a worktree choice on a sub-case.
        ...(this.worktreeOffered() && !parentCaseId ? { worktree: this.worktree() } : {}),
        // The model and effort chosen are not set on the case: they go with the first message.
        status: CaseStatusEnum.PENDING,
        favorite: false,
        removed: false,
      }
      // Namespace-level creation keeps going through the generated client, as before projects existed.
      const created$: Observable<Case> =
        projectId && !parentCaseId ? this.projectState.createCaseInProject(body) : this.caseApi.createCase(body)
      return created$.pipe(
        map((createdCase) => {
          if (this.abandoned(creationContext)) return null
          // The list on screen is the place of the URL: a case created elsewhere would flash in the wrong list until
          // the navigation reloads it.
          if (projectId === this.projectId()) this.caseState.addCase(createdCase)
          const caseId = createdCase.id ?? ''
          this.pendingCaseId.set(caseId)
          return caseId
        })
      )
    }).pipe(map((caseId) => (this.abandoned(creationContext) ? null : caseId)))
  }

  /** What is chosen here for the first message, as the choice the case chat keeps. */
  private chosenSettings(): ComposerSettings {
    const model = this.modelName()
    // A model that the picker does not list once the models are read is neither sent nor kept (#2142): the agent's own
    // model applies, so that a stale name never stands in the way of the first message.
    const listed = !model || !this.modelsLoaded() || this.isListedModel(model)
    return { modelName: listed ? model : null, reasoningEffort: this.reasoningEffort() }
  }

  /** Whether the picker lists [model], matched the way the server does (case-insensitively). */
  private isListedModel(model: string): boolean {
    return this.modelChoiceList().some((entry) => entry.model !== null && sameModel(entry.model, model))
  }

  /** The choice as the fields of a message: only what was chosen. */
  private messageSettings(): MessageSettings {
    return toMessageSettings(this.chosenSettings())
  }

  /** What the creator is told when creating the case or sending the first message failed. */
  private errorMessage(err: unknown): string {
    return (
      (err as { error?: { message?: string }; message?: string })?.error?.message ||
      (err as Error)?.message ||
      'Could not send the message. Retry to continue with the same case.'
    )
  }

  /** True when the in-flight submit no longer belongs to the displayed composer. */
  private abandoned(creationContext: number): boolean {
    return this.destroyed || this.creationContext !== creationContext
  }
}
