import { CaseUsageComponent } from '../case-usage/case-usage.component'
import { CaseRunCostStateService } from '../../services/case-run-cost-state.service'
import { CaseGitChangesStateService } from '../../services/case-git-changes-state.service'
import { HttpClient, HttpErrorResponse } from '@angular/common/http'
import { BreakpointObserver } from '@angular/cdk/layout'
import { JsonPipe, NgTemplateOutlet } from '@angular/common'
import { MatIcon } from '@angular/material/icon'
import { catchError, defer, firstValueFrom, from, map, of, Subscription, switchMap, tap } from 'rxjs'
import {
  afterNextRender,
  ChangeDetectionStrategy,
  Component,
  computed,
  DestroyRef,
  effect,
  ElementRef,
  inject,
  Injector,
  input,
  NgZone,
  OnDestroy,
  OnInit,
  output,
  signal,
  Signal,
  untracked,
  viewChild,
} from '@angular/core'
import { takeUntilDestroyed, toObservable, toSignal } from '@angular/core/rxjs-interop'
import { SafeHtml } from '@angular/platform-browser'
import { ActivatedRoute } from '@angular/router'
import {
  Actor,
  AddMessageRequest,
  AddMessageRequestModeEnum,
  AgentConfig,
  AgentFinishedEvent,
  AgentRunningEvent,
  AgentSelectedEvent,
  AiModel,
  AiProvider,
  Annotation,
  AnswerEvent,
  Audio as AudioContent,
  Case,
  CaseDebugExportService,
  CaseEvent,
  CaseStatusEvent,
  CaseUpdatedEvent,
  Configuration,
  ErrorEvent,
  ExchangeFileEntryScopeEnum,
  IntentionGeneratedEvent,
  MemberItem,
  MessageEvent as CaseMessageEvent,
  Prompt,
  QuestionEvent,
  QuestionEventQuestionTypeEnum,
  ToolRequestEvent,
  ToolResponseEvent,
  ToolSelectedEvent,
  WarnEvent,
  type CaseWithProject,
} from '@whoz-oss/agentos-api-client'
import {
  AvatarComponent,
  BlueprintDirective,
  ButtonDirective,
  ConfirmDialogComponent,
  CopyButtonComponent,
  DrawerComponent,
  IconButtonComponent,
  IconButtonDirective,
  KebabMenuComponent,
  KebabMenuItem,
} from '@whoz-oss/design-system'
import { CaseStatusGlyphComponent } from '../case-status-glyph/case-status-glyph.component'
import { CaseStateService } from '../../services/case-state.service'
import { ProjectStateService } from '../../services/project-state.service'
import { CaseMemberStateService } from '../../services/case-member-state.service'
import { CaseAgentRoomStateService } from '../../services/case-agent-room-state.service'
import { CaseHandRaise, CaseInvitedAgent } from '../../services/case-agent-room.models'
import { leadingMentionOf, yieldFloorErrorMessage } from '../../services/case-agent-room.utils'
import { DefaultAgentStateService } from '../../services/default-agent-state.service'
import { RecipientOption, RecipientPillComponent } from '../recipient-pill/recipient-pill.component'
import { ComposerRecipient, RecipientChoice, resolveRecipient, stripOffPrefix } from './composer-recipient'
import {
  everyoneMention,
  MemberMention,
  memberMentions,
  mentionsEveryone,
} from '../composer-autocomplete/member-mention'
import { memberLabel } from '../namespace-members/namespace-members.util'
import { avatarUrlsOf, hueOf, initialsOf, PresentMember, presentMembers } from './case-presence'
import { gravatarUrl } from '../../services/gravatar.utils'
import { OAuthAgentosService } from '../../services/oauth-agentos.service'
import { questionElementId, QuestionPanelComponent } from '../question-panel/question-panel.component'
import { ConfigChangeCardComponent } from '../config-change-card/config-change-card.component'
import { MarkdownRendererService } from '../../services/markdown-renderer.service'
import { AgentosCaseRefsDirective } from '../case-reference/agentos-case-refs.directive'
import { caseReference } from '../../services/case-reference.utils'
import { COPY_FEEDBACK_MS, copyText } from '../../services/clipboard.utils'
import { downloadBlob } from '../../utils/download-text-file'
import { DelegationCardComponent } from '../delegation/delegation-card/delegation-card.component'
import { AgentActivity, describeAgentActivity, toolActivityLabel } from '../agent-activity/agent-activity.models'
import { buildDelegations, isCorrelatedDelegateTool } from '../delegation/models/delegation.models'
import { PromptAutocompleteComponent } from '../prompt-autocomplete/prompt-autocomplete.component'
import { EffortOption, messageEffortLabel, parseEffortCommand } from '../composer-autocomplete/effort-command'
import { AgentAutocompleteComponent } from '../agent-autocomplete/agent-autocomplete.component'
import { CaseSettingsComponent } from '../case-settings/case-settings.component'
import { findModelChoice, ModelChoice, modelChoices, parseModelCommand } from '../composer-autocomplete/model-command'
import { stripSettingsCommand } from '../composer-autocomplete/settings-command'
import { AiModelStateService } from '../../services/ai-model-state.service'
import { EffectiveSettingsStateService } from '../../services/effective-settings-state.service'
import { chatModelOptions, withEffortSupport } from '../../services/chat-model.utils'
import { ModelOption } from '../agent-config-form/model-options'
import { parseBtwCommand } from '../composer-autocomplete/btw-command'
import { SideQuestionStateService } from '../../services/side-question-state.service'
import { FileAutocompleteComponent } from '../file-autocomplete/file-autocomplete.component'
import {
  buildReferenceMention,
  FileSuggestion,
  mergeFileReferences,
  withoutFileReferences,
} from '../composer-autocomplete/file-mention'
import { ComposerAutocompleteService } from '../composer-autocomplete/composer-autocomplete.service'
import { USER_PREFERENCES_PORT } from '../../services/user-preferences.service'
import { COARSE_POINTER_QUERY, MOBILE_SHELL_QUERY } from '../../layout/layout-breakpoints'
import { ComposerStatusComponent } from '../composer-status/composer-status.component'
import { resolveComposerStatus } from '../composer-status/composer-status.utils'
import {
  ComposerMicControl,
  ComposerPrimaryAction,
  ComposerToolbarComponent,
} from '../composer-toolbar/composer-toolbar.component'
import { ComposerDraftService } from '../../services/composer-draft.service'
import {
  ExchangeFileRef,
  ExchangeOpenRequest,
  ExchangeSelectionAction,
  ExchangeStateService,
} from '../../services/exchange-state.service'
import { ExchangeDrawerWidthService } from '../../services/exchange-drawer-width.service'
import { exchangeMutationScope, isImageFile } from '../../services/exchange-content.utils'
import { ExchangeReferenceToggle } from '../exchange-drawer/exchange-drawer.component'
import { buildSelectionMessage } from '../exchange-content-viewer/exchange-selection-message'
import { parseProposal } from '../exchange-content-viewer/exchange-proposal'
import { ExchangeSelectionRequestService } from '../../services/exchange-selection-request.service'
import { ExchangeShellComponent } from '../exchange-shell/exchange-shell.component'
import { CaseMembersComponent } from '../case-members/case-members.component'
import { ShareOfferBannerComponent } from '../share-offer-banner/share-offer-banner.component'
import {
  deleteMessageErrorMessage,
  effectiveConversation,
  findLegitimateAnswer,
  handRaiseContextOf,
  isAuthorOf,
  isTeammateOf,
  rerunErrorMessage,
  rerunTargetOf,
  runningAfter,
  senderLabel,
  textOfMessage,
  withText,
} from './case-chat.utils'
import { MessageActionsComponent } from '../message-actions/message-actions.component'
import { MessageEditorComponent } from '../message-editor/message-editor.component'
import { ComposerAttachmentsService } from '../composer-attachments/composer-attachments.service'
import {
  isNamespaceTargeted,
  joinAttachmentMentions,
  joinMentionLines,
  MentionedFile,
  mentionScopeWord,
  scopeDisplayWord,
  resolveUploadScope,
  splitAttachmentMentions,
} from '../composer-attachments/composer-attachments.utils'
import { FileChipComponent } from '../file-chip/file-chip.component'
import { MessageImageComponent } from '../message-image/message-image.component'
import { configChangeQuestionIds } from './config-change-questions'
import { buildTurnMetrics, formatTurnDuration, latestContextUsage, TurnMetrics } from './turn-metrics'
import { groupToolCalls, summarizeToolGroup, ToolGroupSummary, toolRunKey } from './tool-call-groups'
import { writtenExchangeFiles, writtenFilesOfCalls } from './exchange-written-files'
import { CostPipe } from '../../pipes/cost.pipe'
import { TokenCountPipe } from '../../pipes/token-count.pipe'
import { AudioMessageComponent } from '../audio-message/audio-message.component'
import { VoiceRecorderService } from '../voice-recorder/voice-recorder.service'
import { VoiceCapabilityStateService } from '../../services/voice-capability-state.service'
import { UserStateService } from '../../services/user-state.service'
import { ExecutionNotice, TechnicalItem, TimelineItem, ToolCall } from './case-chat.models'
import { ComposerAttachmentsComponent } from '../composer-attachments/composer-attachments.component'
import { VoiceRecorderComponent } from '../voice-recorder/voice-recorder.component'
import { CostPauseCardComponent } from '../cost-pause-card/cost-pause-card.component'
import { AnnotationChipComponent } from '../annotation-chip/annotation-chip.component'
import { MessageAnnotatorComponent } from '../message-annotator/message-annotator.component'
import {
  annotationsOf,
  DraftAnnotation,
  MAX_ANNOTATIONS_PER_MESSAGE,
  toAnnotationRequests,
} from '../message-annotator/message-annotations'

/** Rendered size of a presence avatar in the header, in CSS pixels (see .case-chat__presence-person). */
const PRESENCE_AVATAR_SIZE = 32

/** Threshold (px) from the bottom of the scroll container below which we consider "at bottom". */
const SCROLL_BOTTOM_THRESHOLD = 64

/**
 * Debounce delay (ms) before closing the EventSource after a terminal CaseStatusEvent.
 *
 * Closing the stream is the one irreversible side effect triggered by a terminal status.
 * The SSE protocol has no boundary marker between replayed history and live events, so a
 * burst of replayed frames (e.g. KILLED then IDLE on reopen) must collapse into a single
 * decision on the FINAL value. This heuristic should be removed once the protocol exposes
 * a history/live boundary.
 */
const TERMINAL_CLOSE_DEBOUNCE_MS = 300

/**
 * How long to wait before refreshing the exchanges after teammates posted files: a replayed history delivers all its
 * messages at once, and one refresh is enough for the lot.
 */
const EXCHANGE_REFRESH_DEBOUNCE_MS = 300

/**
 * `EventSource.CLOSED`, spelled out: the browser gave up and will not reconnect.
 *
 * Read as a literal rather than off the constructor, which the specs replace with a fake that
 * carries none of the statics — comparing against an undefined constant would call every
 * transport hiccup a dead stream.
 */
const EVENT_SOURCE_CLOSED = 2

/** True when the user has an active text selection (e.g. preparing to copy). */
function hasActiveSelection(): boolean {
  const selection = window.getSelection()
  return !!selection && selection.toString().length > 0
}

/**
 * CaseChatComponent — real-time chat view for an active case.
 *
 * Direct SSE connection to /api/cases/:caseId/events.
 * Accumulates all CaseEvents, renders MessageEvents and ToolRequest/Response items in order.
 *
 * Scroll behaviour:
 * - The messages area fills available height and scrolls independently.
 * - The composer (input + actions) is always visible at the bottom.
 * - "Magnetic" auto-scroll: while the user is at the bottom, new content
 *   automatically scrolls the view down. Scrolling up breaks the magnet.
 * - A floating "scroll to bottom" button appears when not at the bottom.
 */
@Component({
  selector: 'agentos-case-chat',
  host: {
    // Files pasted anywhere on the chat screen, not only into the textarea (see ComposerAttachmentsService).
    '(document:paste)': 'onDocumentPaste($event)',
  },
  imports: [
    AgentosCaseRefsDirective,
    AudioMessageComponent,
    AvatarComponent,
    BlueprintDirective,
    ButtonDirective,
    CaseMembersComponent,
    CaseStatusGlyphComponent,
    CaseUsageComponent,
    ComposerStatusComponent,
    ComposerToolbarComponent,
    ConfigChangeCardComponent,
    ConfirmDialogComponent,
    CopyButtonComponent,
    CostPipe,
    DelegationCardComponent,
    DrawerComponent,
    ExchangeShellComponent,
    FileChipComponent,
    MessageImageComponent,
    IconButtonComponent,
    IconButtonDirective,
    JsonPipe,
    KebabMenuComponent,
    MatIcon,
    MessageActionsComponent,
    MessageEditorComponent,
    NgTemplateOutlet,
    QuestionPanelComponent,
    RecipientPillComponent,
    ShareOfferBannerComponent,
    TokenCountPipe,
    ComposerAttachmentsComponent,
    PromptAutocompleteComponent,
    FileAutocompleteComponent,
    AgentAutocompleteComponent,
    CaseSettingsComponent,
    VoiceRecorderComponent,
    CostPauseCardComponent,
    AnnotationChipComponent,
    MessageAnnotatorComponent,
  ],
  providers: [
    ComposerAttachmentsService,
    ComposerAutocompleteService,
    VoiceRecorderService,
    SideQuestionStateService,
    CaseRunCostStateService,
    CaseGitChangesStateService,
  ],
  templateUrl: './case-chat.component.html',
  changeDetection: ChangeDetectionStrategy.Eager,
  styleUrl: './case-chat.component.scss',
})
export class CaseChatComponent implements OnInit, OnDestroy {
  private readonly route = inject(ActivatedRoute)
  private readonly http = inject(HttpClient)
  private readonly zone = inject(NgZone)
  private readonly destroyRef = inject(DestroyRef)
  private readonly injector = inject(Injector)
  private readonly markdown = inject(MarkdownRendererService)
  private readonly exchangeState = inject(ExchangeStateService)
  private readonly selectionRequests = inject(ExchangeSelectionRequestService)
  /** Id of the selection request whose message was posted, while its first agent answer is awaited. */
  private awaitedSelectionRequest: string | null = null

  private readonly config = inject(Configuration)
  private readonly debugExport = inject(CaseDebugExportService)
  protected readonly preferences = inject(USER_PREFERENCES_PORT)
  /** Whether the usage strip is shown (user preference; hidden by default on narrow screens). */
  protected readonly showUsage: Signal<boolean> = this.preferences.showUsage
  /** Whether the shell is in its phone layout (MOBILE_SHELL_QUERY): the header is then a single compact bar. */
  protected readonly isPhone = toSignal(
    inject(BreakpointObserver)
      .observe(MOBILE_SHELL_QUERY)
      .pipe(map((state) => state.matches)),
    { initialValue: false }
  )
  /** Whether the primary pointer is a finger (COARSE_POINTER_QUERY): no key hints in the composer status line. */
  protected readonly isTouch = toSignal(
    inject(BreakpointObserver)
      .observe(COARSE_POINTER_QUERY)
      .pipe(map((state) => state.matches)),
    { initialValue: false }
  )
  private readonly caseState = inject(CaseStateService)
  private readonly projectState = inject(ProjectStateService)
  private readonly oauthService = inject(OAuthAgentosService)
  private readonly aiModels = inject(AiModelStateService)
  private readonly effectiveSettingsState = inject(EffectiveSettingsStateService)
  private readonly userState = inject(UserStateService)
  private readonly memberState = inject(CaseMemberStateService)
  private readonly agentRoom = inject(CaseAgentRoomStateService)
  /** The default agent of the namespace: who a message goes to in a new room, before any agent has been selected. */
  private readonly defaultAgents = inject(DefaultAgentStateService)
  /** The reply typed and not sent, kept per case until it is sent (#1812). */
  private readonly drafts = inject(ComposerDraftService)

  /** Right-side file-exchange drawer open state + entry-point badge count. */
  protected readonly exchangeOpen = signal(false)
  /** Width of the right drawer, resizable and shared with the case home. */
  protected readonly drawerWidth = inject(ExchangeDrawerWidthService)
  /** Exchange files picked in the drawer: shown as chips, referenced (never uploaded) by the next message. */
  protected readonly referencedFiles = signal<ExchangeFileRef[]>([])
  /** How many files changed in the Git workspace of the case; null (no badge) when there is none or it is unknown. */
  private readonly gitChanges = inject(CaseGitChangesStateService)
  protected readonly changedFileCount = this.gitChanges.count
  protected readonly filesButtonTitle = computed(() => {
    const count = this.changedFileCount() ?? 0
    return count > 0 ? `Files · ${count} changed file${count === 1 ? '' : 's'}` : 'Files'
  })
  /** Comments written on passages of the messages, shown as chips: they go with the next message. */
  protected readonly annotations = signal<DraftAnnotation[]>([])

  /** Files staged on the next message (component-scoped instance, see providers). */
  protected readonly attachments = inject(ComposerAttachmentsService)
  protected readonly autocomplete = inject(ComposerAutocompleteService)
  /** The aside of the /btw side questions: component-scoped, so each chat has its own and it ends with the chat. */
  protected readonly sideQuestions = inject(SideQuestionStateService)
  /** The answer of the aside, rendered like an agent message. */
  protected readonly sideAnswerHtml = computed<SafeHtml>(() => {
    const answer = this.sideQuestions.answer()
    return answer ? this.renderMarkdown(answer) : ''
  })
  /** Voice messages: the recorder is component-scoped (microphone released with the host), the capability is app-wide. */
  protected readonly voice = inject(VoiceRecorderService)
  protected readonly voiceCapability = inject(VoiceCapabilityStateService)
  /** Attaching goes through the case exchange: same write gate as the drawer's upload button. */
  protected readonly canAttach = this.exchangeState.canWriteCase
  /** Run cost of this case, polled once for the usage strip and the cost pause card (component-scoped, see providers). */
  private readonly runCost = inject(CaseRunCostStateService)
  /** The run waits for its cost decision: the cost pause card then takes the place of the composer. */
  protected readonly runCostPaused = this.runCost.paused
  private readonly host = inject<ElementRef<HTMLElement>>(ElementRef)
  /**
   * Files can be staged (picker + drop) only when the composer itself is usable: staging on
   * a terminal case would be a dead end, and staging during an upload batch would be
   * silently skipped by the in-flight loop.
   */
  protected readonly canStageFiles = computed(
    () =>
      this.canAttach() &&
      !this.isRunning() &&
      !this.composerClosed() &&
      !this.attachments.isUploading() &&
      !this.voice.isBusy()
  )

  protected toggleExchange(): void {
    this.exchangeOpen.update((v) => !v)
  }

  // caseId and namespaceId are read from query params (?case=...&ns=...).
  // The case-shell renders this component directly (not via router-outlet),
  // so route params are empty — all context comes through query params.
  //
  // caseId is kept as a plain field (updated in ngOnInit on queryParams changes) so that
  // all SSE callbacks and HTTP calls always reference the current case without going
  // through a signal read inside a zone.runOutsideAngular context.
  protected caseId = this.route.snapshot.queryParams['case'] as string
  protected readonly namespaceId = this.route.snapshot.queryParams['ns'] as string

  /**
   * Reactive case ID — updated in sync with the queryParams subscription so that
   * computed signals that derive from it (e.g. activeCase) are always in sync with
   * the currently displayed case, even when the case list has not changed (no SSE).
   */
  private readonly _activeCaseId = signal<string>(this.route.snapshot.queryParams['case'] as string)

  /** Display name used for the streaming assistant bubble (before final MessageEvent arrives). */
  protected readonly agentDisplayName = computed(() => {
    // Prefer the latest orchestration signal if present.
    // Fall back to a generic label.
    const all = this.events()
    for (let i = all.length - 1; i >= 0; i--) {
      const e = all[i]
      if (!e) continue

      if (e.type === 'AgentRunningEvent' || e.type === 'AgentSelectedEvent' || e.type === 'AgentFinishedEvent') {
        const name = e.agentName
        if (name && name.trim().length > 0) return name
      }

      if (e.type === 'MessageEvent' && e.actor.role === 'AGENT' && e.actor.displayName) {
        return e.actor.displayName
      }
    }
    return 'Assistant'
  })

  private eventSource: EventSource | null = null

  private readonly composerInput = viewChild<ElementRef<HTMLTextAreaElement>>('composerInput')
  private readonly messagesContainer = viewChild<ElementRef<HTMLDivElement>>('messagesContainer')
  /** The list of the messages, where passages are selected to be commented. */
  protected readonly messagesElement = computed(() => this.messagesContainer()?.nativeElement ?? null)
  private readonly annotator = viewChild(MessageAnnotatorComponent)
  private readonly promptAutocompleteRef = viewChild(PromptAutocompleteComponent)
  private readonly settings = viewChild(CaseSettingsComponent)
  // The pickers live in the shared settings component: the autocomplete service drives them from here.
  private readonly effortAutocompleteRef = computed(() => this.settings()?.effortPicker())
  private readonly modelAutocompleteRef = computed(() => this.settings()?.modelPicker())
  private readonly agentAutocompleteRef = viewChild(AgentAutocompleteComponent)
  private readonly fileAutocompleteRef = viewChild(FileAutocompleteComponent)

  protected readonly events = signal<CaseEvent[]>([])

  /**
   * Pre-computed markdown HTML per event id, of what the message shows as its text (see [bodyOf]).
   * Populated at SSE ingestion time so the computed() timeline stays synchronous.
   */
  private readonly messageHtmlCache = new Map<string, SafeHtml>()

  // ---------------------------------------------------------------------------
  // Edit and re-run of a user message
  // ---------------------------------------------------------------------------

  /** Id of the user message whose bubble is the editor, if any: one at a time. */
  private readonly editingId = signal<string | null>(null)

  /**
   * The re-run on its way: the message it replaces and the text that was sent. Set when the user sends, lifted
   * when the server's re-run message comes back on the stream (or when the request fails).
   *
   * It never touches [events]: the log only grows. The timeline hides what followed the message and shows the
   * new text in its place, so nothing blinks between the send and the answer of the server.
   */
  protected readonly pendingRerun = signal<{ targetId: string; text: string } | null>(null)

  /** Why the last re-run was refused, shown under the message it concerns. */
  protected readonly rerunError = signal<{ eventId: string; message: string } | null>(null)

  /**
   * The conversation as it effectively stands: the log without what a re-run replaced (see
   * [effectiveConversation], the same rule as the server). The log itself, [events], stays whole.
   */
  private readonly effectiveEvents = computed(() => effectiveConversation(this.events()))

  /**
   * What the timeline, the delegations and the activity line read: the effective conversation and, while a re-run
   * is on its way, its optimistic form, where the message being replaced shows the new text and nothing follows it.
   */
  private readonly conversationEvents = computed<CaseEvent[]>(() => {
    const effective = this.effectiveEvents()
    const pending = this.pendingRerun()
    if (!pending) return effective
    const index = effective.findLastIndex((event) => event.id === pending.targetId)
    const target = index >= 0 ? effective[index] : undefined
    if (target?.type !== 'MessageEvent') return effective
    return [...effective.slice(0, index), withText(target, pending.text)]
  })

  /**
   * The markdown of the text being re-run: [messageHtmlCache] holds the one of the original text. The files the
   * text carries are shown as chips, not rendered.
   */
  private readonly pendingHtml = computed<SafeHtml>(() => {
    const pending = this.pendingRerun()
    return pending ? this.renderMarkdown(splitAttachmentMentions(pending.text).body) : ''
  })

  /** The message being edited, as long as it is still part of the conversation. */
  protected readonly activeEditId = computed<string | null>(() => {
    const id = this.editingId()
    return id !== null && this.conversationEvents().some((event) => event.id === id) ? id : null
  })

  protected inputValue = signal(this.drafts.load(this.caseId))
  protected isRunning = signal(false)
  /** How many people hold a role on the case (admins and members); 0 until they are loaded. */
  protected readonly memberCount = signal(0)

  /** The tooltip of the Participants button of the header: how many people are on the case, once it is shared. */
  protected readonly shareTitle = computed(() =>
    this.memberCount() > 1 ? `Participants · ${this.memberCount()}` : 'Participants'
  )

  /**
   * Team chat is not something the user switches: it holds exactly while the case is shared with at least one other
   * person. Messages are then shared without starting an agent, and the stream is the collaborative one, so that the
   * others' messages arrive live even while the case is idle.
   */
  protected readonly teamChat = computed(() => this.memberCount() > 1)

  /** The agents invited into the case as silent observers (the "room"); empty until they are loaded. */
  protected readonly invitedAgents = signal<CaseInvitedAgent[]>([])

  /**
   * The case is a room as soon as it is shared with someone else OR has invited agents, a person alone with their
   * agents included. A room is read on the collaborative stream (which carries the raised hands even while the case is
   * idle), and its messages are plain messages to the room unless an agent is addressed: that is what lets the invited
   * agents listen and raise their hand, where the legacy solo mode would send every message to the default agent.
   * Without invited agents and with nobody else, nothing changes: the case is the legacy solo conversation.
   */
  protected readonly roomChat = computed(() => this.teamChat() || this.invitedAgents().length > 0)

  /** The tooltip of the invited agents chip of the header. */
  protected readonly invitedAgentsTitle = computed(
    () =>
      `Invited agents: ${this.invitedAgents()
        .map((agent) => agent.name)
        .join(', ')}`
  )

  /** The people the case is shared with, as last read. */
  private readonly memberDirectory = signal<MemberItem[]>([])

  /** Lowercase user ids of the guests of the case: members with no role on its namespace. */
  private readonly guestIds = computed(
    () =>
      new Set(
        this.memberDirectory()
          .filter((member) => member.guest === true)
          .map((member) => member.id.toLowerCase())
      )
  )

  /** What the info icon next to the name of a guest says, as tooltip and accessible label. */
  protected readonly guestInfo =
    'Guest: not a member of this namespace. They can read this conversation and the case files, and post messages ' +
    'to the people of the case. They cannot see the namespace files nor address an agent.'

  /**
   * Name of each person of the case by lowercase user id: their name, else their email. It names the senders whose
   * events carry no usable name, the service having fallen back to their id.
   */
  private readonly memberLabels = computed(
    () => new Map(this.memberDirectory().map((member) => [member.id.toLowerCase(), memberLabel(member)] as const))
  )

  /** The people the composer can mention with `@`: the others of a shared case, nobody otherwise. */
  protected readonly mentionableMembers = computed<MemberMention[]>(() =>
    this.teamChat() ? memberMentions(this.memberDirectory(), this.currentUserId()) : []
  )

  /** Ids of the users who have this case open right now, as the server last said on the stream. */
  private readonly presentUserIds = signal<string[]>([])

  /**
   * The members of the case looking at it, for the avatars of the header: only in a shared case, where somebody else
   * can be there, and only once somebody is.
   */
  protected readonly presentPeople = computed<PresentMember[]>(() =>
    this.teamChat() ? presentMembers(this.memberDirectory(), this.presentUserIds(), this.currentUserId()) : []
  )

  /**
   * Gravatar of each member of the case, by lowercase user id, where one can be computed: for the avatars of the header
   * and of the teammates' turns. A member missing from the map shows their initials, as one whose Gravatar does not
   * exist does (`ds-avatar` falls back on a failed load).
   */
  protected readonly memberAvatars = toSignal(
    toObservable(this.memberDirectory).pipe(
      switchMap((members) =>
        from(
          avatarUrlsOf(
            members.map((member) => ({ id: member.id, email: member.email ?? '' })),
            (email) => gravatarUrl(email, PRESENCE_AVATAR_SIZE)
          ).then((urls) => new Map(Array.from(urls, ([id, url]) => [id.toLowerCase(), url] as const)))
        )
      )
    ),
    { initialValue: new Map<string, string>() }
  )

  /**
   * Everyone `@all` notifies: the other members of a shared case, with their avatars. Null outside a shared case and
   * below two people, where the `@all` row is not offered. A member whose handle is `all` stays in it.
   */
  protected readonly everyone = computed(() => everyoneMention(this.mentionableMembers(), this.memberAvatars()))

  /** Tooltip of the avatars: who is here. */
  protected readonly presenceTitle = computed(
    () =>
      `Here now: ${this.presentPeople()
        .map((person) => person.label)
        .join(', ')}`
  )
  protected readonly sendError = signal('')
  /** The text of `sendError` when it comes from a failed send: only that error offers Retry. */
  private readonly retryableError = signal<string | null>(null)
  /** A message is on its way: its comments are already taken, removing one now would not take it out of it. */
  protected readonly sending = signal(false)
  /** Why the last send went to the team instead of an agent (a turn started meanwhile), shown as a status. */
  protected readonly sendHint = signal('')
  /** What the user chose in the recipient pill: reset on a case switch, never stored. */
  private readonly recipientChoice = signal<RecipientChoice>({ kind: 'auto' })
  /** The default agent of the namespace, read once when the chat opens; null while unknown or when there is none. */
  private readonly defaultAgentName = signal<string | null>(null)
  private readonly selectedTeamAgent = signal<string | null>(null)

  /**
   * Whether the current user is a guest of the case: somebody with no role on its namespace, who can read it and chat
   * with its people but not address an agent. Until the members are known nobody is taken for a guest.
   */
  protected readonly isGuest = computed(() =>
    this.memberDirectory().some(
      (member) => member.id.toLowerCase() === this.currentUserId()?.toLowerCase() && member.guest === true
    )
  )

  /**
   * Whether the user may start an agent turn from this composer: not a guest, and holding Case WRITE (the server
   * refuses `AGENT` with a 403 otherwise). False until the rights are known, so the safe default is the team.
   */
  protected readonly canAddressAgents = computed(() => this.canManageRoom())

  /** Who receives the message being typed: the single decision read by the pill, the send button and the post. */
  protected readonly recipient = computed<ComposerRecipient>(() =>
    resolveRecipient({
      text: this.inputValue(),
      room: this.roomChat() || this.isGuest(),
      shared: this.teamChat(),
      canAddressAgents: this.canAddressAgents(),
      running: this.isRunning(),
      choice: this.recipientChoice(),
      pickedAgent: this.selectedTeamAgent(),
      invitedAgents: this.invitedAgents().map((agent) => agent.name),
      knownAgents: this.autocomplete.agentNames(),
      memberHandles: this.mentionableMembers().map((member) => member.handle),
      lastAgent: this.lastSelectedAgent(),
      defaultAgent: this.defaultAgentName(),
    })
  )

  /** The agent the next message goes to, null when it goes to the team (or in a solo case). */
  private readonly recipientAgentName = computed(() => {
    const recipient = this.recipient()
    return recipient.kind === 'agent' ? recipient.agentName : null
  })

  /** The lines of the menu of the pill: the agent of the last turn, the invited ones, the default one, the team. */
  protected readonly recipientOptions = computed<RecipientOption[]>(() => {
    const choice = this.recipientChoice()
    const autoAgent = this.lastSelectedAgent() ?? this.defaultAgentName()
    const candidates: Array<{ name: string; label: string; choice: RecipientChoice }> = []
    if (autoAgent) {
      candidates.push({
        name: autoAgent,
        label: this.lastSelectedAgent() ? `@${autoAgent} · last turn` : `@${autoAgent} · default`,
        choice: { kind: 'auto' },
      })
    }
    for (const agent of this.invitedAgents()) {
      candidates.push({ name: agent.name, label: `@${agent.name}`, choice: { kind: 'agent', agentName: agent.name } })
    }
    const defaultAgent = this.defaultAgentName()
    if (defaultAgent) {
      candidates.push({
        name: defaultAgent,
        label: `@${defaultAgent} · default`,
        choice: { kind: 'agent', agentName: defaultAgent },
      })
    }
    const seen = new Set<string>()
    const options: RecipientOption[] = []
    for (const candidate of candidates) {
      if (seen.has(candidate.name)) continue
      seen.add(candidate.name)
      const selected =
        candidate.choice.kind === 'auto'
          ? choice.kind === 'auto'
          : choice.kind === 'agent' && choice.agentName === candidate.name
      options.push({
        key: `agent:${candidate.name}`,
        label: candidate.label,
        icon: 'smart_toy',
        choice: candidate.choice,
        selected,
      })
    }
    options.push({
      key: 'team',
      label: 'Team only',
      icon: 'group',
      choice: { kind: 'team' },
      selected: choice.kind === 'team',
    })
    return options
  })

  protected onRecipientChosen(choice: RecipientChoice): void {
    this.recipientChoice.set(choice)
  }

  /**
   * True once the browser gave up on the event stream for good — EventSource reaching CLOSED.
   *
   * A deleted or no longer readable case is refused with a 404 and lands here (#1616), but so
   * does any other answer that is not a 200 `text/event-stream`: a backend being restarted, a
   * session that expired. Hence a notice that does not swear the case is gone, and a Retry.
   * A mere transport hiccup leaves this false, since EventSource reconnects by itself.
   */
  protected readonly streamUnavailable = signal(false)

  /**
   * True once the case itself has been confirmed gone, which only a 404 on the case says.
   *
   * EventSource reports no status, so a dead stream alone cannot tell a deleted case from a
   * backend restarting behind the proxy. Closing the composer on the stream alone would refuse
   * a message to a perfectly healthy case for as long as the backend is coming back up.
   */
  protected readonly caseGone = signal(false)

  /** The existence check in flight, dropped when the chat moves to another case or retries. */
  private caseProbe: Subscription | null = null

  /**
   * Derived terminal state — true when the effective case status is KILLED or ERROR.
   * Because this is a computed from `caseStatus` (itself last-writer-wins from `_sseStatus`),
   * it self-corrects the moment the final replayed status frame lands: a KILLED frame
   * followed by an IDLE frame resolves to false with no extra bookkeeping.
   */
  protected readonly isTerminal = computed(() => {
    const s = this.caseStatus()
    return s === 'KILLED' || s === 'ERROR'
  })

  /**
   * Nothing can be posted: the case has ended, or it is confirmed gone. Every way of posting — the
   * textarea, send, Continue, the mic, staging files — reads this, so that none is left open on a
   * case that would refuse it.
   */
  protected readonly composerClosed = computed(() => this.isTerminal() || this.caseGone())
  /** Passages of the agents' answers can be commented while the case takes messages. */
  protected readonly canAnnotate = computed(() => !this.composerClosed())

  /** Handle for the debounced terminal-close timer. See TERMINAL_CLOSE_DEBOUNCE_MS. */
  private terminalCloseTimer: ReturnType<typeof setTimeout> | null = null

  /** Active case from the shared case list (title + stored status). */
  protected readonly activeCase = computed(
    () => this.caseState.cases().find((c) => c.id === this._activeCaseId()) ?? null
  )

  /**
   * Name of the project the open case belongs to, for the chip of the header (#2121); null at namespace level, and while
   * the list of projects has not arrived (the chip then says nothing rather than a placeholder).
   */
  protected readonly projectName = computed(() => {
    const projectId = (this.activeCase() as CaseWithProject | null)?.projectId
    if (!projectId) return null
    return this.projectState.projects().find((project) => project.id === projectId)?.name ?? null
  })

  /**
   * Raw SSE status — empty string until a CaseStatusEvent arrives for this case.
   * Resets to '' on case switch so the stored status takes over immediately.
   */
  private readonly _sseStatus = signal<string>('')

  /**
   * Effective status driving the header glyph.
   * Priority: SSE event > stored case status > 'IDLE'.
   */
  protected readonly caseStatus = computed(() => this._sseStatus() || this.activeCase()?.status || 'IDLE')

  /** The status in words, for the tooltip and the accessible label of the header glyph. */
  protected readonly statusLabel = computed(() => {
    switch (this.caseStatus()) {
      case 'RUNNING':
        return 'Agent at work'
      case 'PENDING':
      case 'CREATED':
        return 'Starting'
      case 'KILLED':
        return 'Stopped'
      case 'ERROR':
        return 'Ended with an error'
      default:
        return 'Waiting for your message'
    }
  })

  /** Whether the delete confirmation dialog is showing. */
  protected readonly confirmingDelete = signal(false)

  /** Whether the kill confirmation dialog is showing. */
  protected readonly confirmingKill = signal(false)

  /** The user message the rewind confirmation dialog is asking about, or null when it is closed. */
  protected readonly rewindTarget = signal<CaseMessageEvent | null>(null)

  /** A rewind request is in flight: a second one would race the first on the same history. */
  private rewinding = false

  /** The message the delete confirmation dialog is asking about, or null when it is closed. */
  protected readonly deleteMessageTarget = signal<CaseMessageEvent | null>(null)

  /** A delete request is in flight: a second one would race the first on the same history. */
  private deletingMessage = false

  /** The file the delete confirmation dialog is asking about, or null when it is closed. */
  protected readonly deleteFileTarget = signal<MentionedFile | null>(null)

  /** What the delete dialog of a file says: which exchange it leaves, and that the message stays. */
  protected readonly deleteFileMessage = computed(() => {
    const file = this.deleteFileTarget()
    return file
      ? `"${file.name}" will be permanently deleted from the ${scopeDisplayWord(file.scope)} files. ` +
          'The message stays. This cannot be undone.'
      : ''
  })

  /**
   * Overflow menu of the case header, in sections joined by separators (never a leading, trailing or doubled one):
   * - phones only: Participants (with the member count once shared), Files and favorite, which the compact header no
   *   longer shows as buttons, in the order of the bar: participants, files, then favorite;
   * - every size: Show/Hide usage, then "Continue in a new case…" when the shell offers it (see [canContinue]);
   * - Stop and Delete, the destructive actions, kept out of the always-visible icons. Both ask for a confirmation
   *   dialog rather than acting directly; Continue opens its own dialog, in the shell. Stop is disabled once the case
   *   ended.
   * A guest only gets the harmless items (Files, favorite, usage): sharing, Continue, Stop and Delete are not theirs.
   */
  protected readonly caseMenuItems = computed<KebabMenuItem[]>(() => {
    const guest = this.isGuest()
    const sections: KebabMenuItem[][] = []

    if (this.isPhone()) {
      const changed = this.changedFileCount() ?? 0
      const favorite = !!this.activeCase()?.favorite
      const members = this.memberCount()
      const phone: KebabMenuItem[] = []
      if (!guest) {
        phone.push({
          key: 'share',
          label: members > 1 ? `Participants (${members})` : 'Participants',
          icon: 'group_add',
        })
      }
      phone.push({ key: 'files', label: changed > 0 ? `Files (${changed} changed)` : 'Files', icon: 'file_copy' })
      phone.push({
        key: 'favorite',
        label: favorite ? 'Remove from favorites' : 'Add to favorites',
        icon: 'star',
        iconFilled: favorite,
      })
      sections.push(phone)
    }

    const common: KebabMenuItem[] = [
      this.showUsage()
        ? { key: 'usage', label: 'Hide usage', icon: 'visibility_off' }
        : { key: 'usage', label: 'Show usage', icon: 'bar_chart' },
      { key: 'copyId', label: 'Copy case ID', icon: 'content_copy' },
      this.exportingDebug()
        ? { key: 'debugExport', label: 'Preparing debug export…', icon: 'bug_report', disabled: true }
        : { key: 'debugExport', label: 'Download debug export', icon: 'bug_report' },
    ]
    if (this.canContinue() && !guest) {
      common.push({ key: 'continue', label: 'Continue in a new case…', icon: 'drive_file_move' })
    }
    sections.push(common)

    if (!guest) {
      sections.push([
        { key: 'stop', label: 'Stop case', icon: 'cancel', variant: 'danger', disabled: this.isTerminal() },
        { key: 'delete', label: 'Delete case', icon: 'delete', variant: 'danger' },
      ])
    }

    return sections.flatMap((section, index) =>
      index === 0
        ? section
        : [{ key: `sep-${index}`, label: '', variant: 'separator' } satisfies KebabMenuItem, ...section]
    )
  })

  protected onCaseMenuAction(key: string): void {
    if (key === 'files') this.openFilesPanel()
    else if (key === 'share') {
      if (!this.isGuest()) this.openMembersPanel()
    } else if (key === 'favorite') {
      this.starToggled.emit({ id: this.caseId, starred: !this.activeCase()?.favorite })
    } else if (key === 'usage') this.preferences.setShowUsage(!this.showUsage())
    else if (key === 'copyId') this.copyCaseId()
    else if (key === 'debugExport') this.downloadDebugExport()
    else if (key === 'continue') this.continueRequested.emit(this.caseId)
    else if (key === 'stop' && !this.isTerminal()) this.confirmingKill.set(true)
    else if (key === 'delete') this.confirmingDelete.set(true)
  }

  /** What the live region says about the last "Copy case ID": empty at rest, cleared after [COPY_FEEDBACK_MS]. */
  protected readonly copyAnnouncement = signal('')
  private copyAnnouncementTimer: ReturnType<typeof setTimeout> | undefined

  /** Copies the reference of the case (`agentos://case/<uuid>`), the one an agent or a message turns into a link. */
  private copyCaseId(): void {
    void copyText(caseReference(this.caseId)).then((ok) => {
      this.copyAnnouncement.set(ok ? 'Case ID copied' : 'Copy failed')
      clearTimeout(this.copyAnnouncementTimer)
      this.copyAnnouncementTimer = setTimeout(() => this.copyAnnouncement.set(''), COPY_FEEDBACK_MS)
    })
  }

  /** Whether the debug export is being prepared: its menu entry waits, so it cannot be asked twice. */
  protected readonly exportingDebug = signal(false)

  /**
   * Downloads the debug export of the case: a ZIP with every stored event (tool calls included), the sub-cases the
   * user may read and the agents that ran, for whoever investigates a failure. A failure is said under the composer.
   */
  private downloadDebugExport(): void {
    if (this.exportingDebug()) return
    this.exportingDebug.set(true)
    this.sendError.set('')
    this.debugExport
      .download(this.caseId)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: ({ blob, fileName }) => {
          this.exportingDebug.set(false)
          downloadBlob(blob, fileName)
        },
        error: (err: { status?: number } | null) => {
          this.exportingDebug.set(false)
          const status = err?.status
          this.sendError.set(
            status
              ? `The debug export could not be prepared (HTTP ${status}). Try again.`
              : 'The debug export could not be prepared: the server could not be reached. Try again.'
          )
        },
      })
  }

  /** The members request in flight, dropped when the chat moves to another case or asks again. */
  private membersRequest: Subscription | null = null

  /**
   * Reads who the case is shared with, which is what decides [teamChat]. A failure leaves the chat as it is: a
   * plain conversation until the members are known.
   */
  private loadMembers(): void {
    this.membersRequest?.unsubscribe()
    const caseIdAtRequest = this.caseId
    this.membersRequest = this.memberState
      .listMembers(caseIdAtRequest)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (members) => {
          if (this.caseId !== caseIdAtRequest) return
          this.memberDirectory.set(members)
          this.applyMemberCount(members.length)
        },
        error: (err) => console.warn('[CaseChat] Failed to load the members of the case', err),
      })
  }

  /**
   * Takes the number of people the case is shared with into account. Becoming (or ceasing to be) a team
   * discussion changes what the stream subscribes to, so it is reopened; the draft and the timeline are kept.
   */
  private applyMemberCount(count: number): void {
    const wasTeamChat = this.teamChat()
    const wasRoom = this.roomChat()
    this.memberCount.set(count)
    this.settleRoomChange(wasTeamChat, wasRoom)
  }

  /**
   * Reacts to the case becoming (or ceasing to be) a team discussion or a room. A change of what the stream
   * subscribes to (collaborative or not) reopens it; the draft and the timeline are kept.
   */
  private settleRoomChange(wasTeamChat: boolean, wasRoom: boolean): void {
    if (this.teamChat() === wasTeamChat && this.roomChat() === wasRoom) return
    this.selectedTeamAgent.set(null)
    this.autocomplete.effortSuggestions.set([])
    this.autocomplete.modelSuggestions.set([])
    if (this.roomChat() !== wasRoom && (this.eventSource || this.streamUnavailable())) this.retryStream()
    // Only the collaborative stream carries the hands: without a room there is none left to show.
    if (!this.roomChat()) this.handRaises.set([])
  }

  /** The invited agents request in flight, dropped when the chat moves to another case or asks again. */
  private invitedAgentsRequest: Subscription | null = null

  /**
   * Reads the agents invited into the case, which decides with the members whether the case is a room. A failure
   * leaves the chat as it is.
   */
  private loadInvitedAgents(): void {
    this.invitedAgentsRequest?.unsubscribe()
    const caseIdAtRequest = this.caseId
    this.invitedAgentsRequest = this.agentRoom
      .listAgents(caseIdAtRequest)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (agents) => {
          if (this.caseId !== caseIdAtRequest) return
          this.applyInvitedAgents(Array.isArray(agents) ? agents : [])
        },
        error: (err) => console.warn('[CaseChat] Failed to load the invited agents of the case', err),
      })
  }

  private applyInvitedAgents(agents: CaseInvitedAgent[]): void {
    const wasTeamChat = this.teamChat()
    const wasRoom = this.roomChat()
    this.invitedAgents.set(agents)
    this.settleRoomChange(wasTeamChat, wasRoom)
  }

  /** The sharing panel was saved or dismissed: close the drawer, and read the members and agents again, they may have changed. */
  protected onMembersPanelClosed(): void {
    this.exchangeOpen.set(false)
    this.loadMembers()
    this.loadInvitedAgents()
  }

  // ---------------------------------------------------------------------------
  // Hands raised by the invited agents
  // ---------------------------------------------------------------------------

  /** The hands the invited agents have up, as the last `case-hand-raises` frame of the stream said (the whole list). */
  protected readonly handRaises = signal<CaseHandRaise[]>([])

  /** The agent whose floor is being given, while the request is in flight. */
  protected readonly yieldingFloorAgent = signal<string | null>(null)

  /**
   * Whether the current user holds Case WRITE on this case (a case admin, a namespace admin, or a super-admin): only
   * then may they give the floor to a raised hand or dismiss it.
   *
   * Derived from the case's `role`, the loaded member directory, or the user's super-admin flag — with `canAttach()`
   * as an additional positive signal — rather than `canAttach()` alone, because `canAttach()` stays false until the
   * file-exchange drawer initializes for the case.
   */
  protected readonly canManageRoom = computed(() => {
    if (this.isGuest()) return false
    if (this.canAttach()) return true
    if (this.userState.currentUser()?.isAdmin === true) return true
    if (this.activeCase()?.role === 'ADMIN') return true
    const myId = this.currentUserId()?.toLowerCase()
    if (!myId) return false
    return this.memberDirectory().some((member) => member.id.toLowerCase() === myId && member.role === 'ADMIN')
  })

  /** Giving the floor starts an agent turn under the caller's budget: not while a turn runs, nor to who cannot manage. */
  protected readonly canYieldFloor = computed(
    () => this.canManageRoom() && !this.isRunning() && !this.composerClosed() && this.yieldingFloorAgent() === null
  )

  /** Why "Give the floor" is disabled when it is because of a running turn. */
  protected readonly yieldFloorTitle = computed(() =>
    this.isRunning() ? 'Wait for the current turn to finish' : 'Let this agent speak on this point'
  )

  /**
   * Gives the floor to the agent that raised its hand: the server starts a normal turn of that agent, whose messages
   * come through the stream. The running state is set at once, like on a send, and given back when the server refuses
   * (a 409 leaves the hand up, which is why it is not removed here).
   */
  protected yieldFloor(hand: CaseHandRaise): void {
    if (!this.canYieldFloor()) return
    const caseIdAtYield = this.caseId
    this.sendError.set('')
    this.yieldingFloorAgent.set(hand.agentName)
    this.isRunning.set(true)
    this.streamingText.set('')
    this.agentRoom
      .yieldFloor(caseIdAtYield, hand.agentName)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        // Accepted: the turn is on its way, the stream carries it. The hand is lowered by the next frame.
        next: () => undefined,
        complete: () => {
          if (this.caseId === caseIdAtYield) this.yieldingFloorAgent.set(null)
        },
        error: (err: unknown) => {
          console.error('[CaseChat] Failed to give the floor to an agent', err)
          // The chat moved to another case meanwhile: its state was reset, and is not ours to touch.
          if (this.caseId !== caseIdAtYield) return
          this.yieldingFloorAgent.set(null)
          this.isRunning.set(this.isRunningPerLog())
          const failure = err instanceof HttpErrorResponse ? err : undefined
          this.sendError.set(yieldFloorErrorMessage(failure?.status, failure?.error?.message))
        },
      })
  }

  /** Lowers a hand without hearing the agent: it leaves the banner at once, the next frame confirms it. */
  protected dismissHandRaise(hand: CaseHandRaise): void {
    if (!this.canManageRoom()) return
    const caseIdAtDismiss = this.caseId
    this.handRaises.update((current) => current.filter((raised) => raised.agentName !== hand.agentName))
    this.agentRoom
      .dismissHandRaise(caseIdAtDismiss, hand.agentName)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        error: (err: unknown) => {
          console.error('[CaseChat] Failed to dismiss a raised hand', err)
          if (this.caseId !== caseIdAtDismiss) return
          // Still up on the server: put it back, in the order it was raised.
          this.handRaises.update((current) =>
            current.some((raised) => raised.agentName === hand.agentName)
              ? current
              : [...current, hand].sort((a, b) => a.raisedAt.localeCompare(b.raisedAt))
          )
          this.sendError.set('The hand could not be dismissed. Try again.')
        },
      })
  }

  /** The chip of the invited agents opens the sharing panel, where they are managed; a guest has no such panel. */
  protected onInvitedAgentsClick(): void {
    if (!this.isGuest()) this.openMembersPanel()
  }

  /**
   * Who gave the floor, for the marker of the timeline: the author of the message as the event itself names them
   * (You for the current user, else their name), never a name the message context claims.
   */
  protected handoffGiver(event: CaseMessageEvent): string {
    return this.actorLabel(event.actor)
  }

  /** Whether a message is the one that gave an agent the floor: a room marker, not a message to edit, re-run or rewind. */
  protected isHandoffMessage(message: CaseMessageEvent): boolean {
    return handRaiseContextOf(message) !== null
  }

  /** The chat models the case can be switched to, loaded once for the namespace (empty until then, or on failure). */
  private readonly availableModels = signal<ModelOption[]>([])

  /** The models of the namespace as loaded, and the providers they run on: what tells whether the effort applies. */
  private readonly availableAiModels = signal<AiModel[]>([])
  private readonly modelProviders = signal<AiProvider[]>([])

  /**
   * The /model picker entries: the way back to the agents' own models, then the models of the namespace, flagged when
   * their provider takes no reasoning effort.
   */
  private readonly modelChoiceList = computed(() =>
    withEffortSupport(modelChoices(this.availableModels()), this.availableAiModels(), this.modelProviders())
  )

  /** Which panel is active in the right drawer: files exchange or case members. */
  protected readonly drawerPanel = signal<'files' | 'members'>('files')

  protected openFilesPanel(): void {
    this.drawerPanel.set('files')
    this.exchangeOpen.set(true)
  }

  protected openMembersPanel(): void {
    this.fileOpenRequest.set(null)
    this.drawerPanel.set('members')
    this.exchangeOpen.set(true)
  }

  /** The file the chat asks the Files panel to show; each request has its own `seq`, so a second click on a file counts. */
  protected readonly fileOpenRequest = signal<ExchangeOpenRequest | null>(null)
  private openSeq = 0

  /** Open button of a file an agent wrote: the Files panel opens on it. */
  protected openExchangeFile(ref: ExchangeFileRef): void {
    this.drawerPanel.set('files')
    this.exchangeOpen.set(true)
    this.fileOpenRequest.set({ ref, seq: ++this.openSeq })
  }

  protected readonly writtenFilesOfCalls = writtenFilesOfCalls

  protected fileLabel(ref: ExchangeFileRef): string {
    return ref.path.split('/').pop() || ref.path
  }

  protected openFileTitle(ref: ExchangeFileRef): string {
    return `Open ${scopeDisplayWord(ref.scope)}:${ref.path} in the files panel`
  }

  // Header action outputs — handled by CaseShellComponent
  readonly starToggled = output<{ id: string; starred: boolean }>()
  readonly deleteRequested = output<string>()
  readonly updateRequested = output<{ id: string; title?: string; runCostThreshold?: number | null }>()

  /**
   * Whether "Continue in a new case…" is offered in the case menu: the shell passes whether the user can write the case.
   * Off by default, so that a chat hosted elsewhere shows no dead entry.
   */
  readonly canContinue = input(false)

  /**
   * The shell lets the case bar carry the navigation (☰ and (+)) on phones, in place of its own top bar. Off by default,
   * so that a chat hosted elsewhere shows no dead button.
   */
  readonly compactNav = input(false)

  /** Dot on ☰: there are unread notifications (the shell reads the bell's state). */
  readonly navUnread = input(false)

  /** ☰ was clicked: the shell opens its case drawer. */
  readonly navRequested = output<void>()

  /** (+) was clicked: the shell opens the new case composer. */
  readonly createRequested = output<void>()

  /** The user asked to continue this case in a new case (same or another namespace); the shell opens the dialog. Carries the case id. */
  readonly continueRequested = output<string>()

  /**
   * The offer to share the case, made right after "Continue in a new case…": the shell passes it only while the case on display is
   * the one it was made for, and null otherwise. Never persisted: it lives in the shell, so a reload makes no offer.
   */
  readonly shareOffer = input<{ namespaceName: string } | null>(null)

  /** The offer was taken or declined: the shell forgets it. */
  readonly shareOfferClosed = output<void>()

  /** "Share...": the share panel opens on the case, and the offer is spent (the panel takes over from the banner). */
  protected onShareOfferAccepted(): void {
    this.openMembersPanel()
    this.shareOfferClosed.emit()
  }

  /** "Not now": the offer is spent, nothing else changes. */
  protected onShareOfferDismissed(): void {
    this.shareOfferClosed.emit()
  }

  // ---------------------------------------------------------------------------
  // Inline header edit (title + runCostThreshold)
  // ---------------------------------------------------------------------------

  /** Whether the header is in edit mode. */
  protected readonly isEditing = signal(false)
  protected readonly draftTitle = signal('')
  protected readonly draftThreshold = signal<string>('')

  protected startEdit(): void {
    const c = this.activeCase()
    if (!c) return
    this.draftTitle.set(c.title ?? '')
    this.draftThreshold.set(c.runCostThreshold != null ? String(c.runCostThreshold) : '')
    this.isEditing.set(true)
  }

  protected cancelEdit(): void {
    this.isEditing.set(false)
  }

  protected commitEdit(): void {
    const c = this.activeCase()
    if (!c?.id) return
    const title = this.draftTitle().trim()
    if (!title) return // empty title not allowed
    const rawThreshold = this.draftThreshold().trim()
    // Empty threshold: the server does not support removing the threshold via this endpoint
    // (a missing key is treated as "keep existing"). We simply omit the field from the patch
    // so the server keeps its value and the UI stays coherent after the response is merged back.
    // A non-empty value must be a valid positive number.
    if (rawThreshold !== '') {
      const parsed = parseFloat(rawThreshold)
      if (isNaN(parsed) || parsed < 0) return
    }
    const parsedThreshold = rawThreshold === '' ? undefined : parseFloat(rawThreshold)
    this.isEditing.set(false)
    this.updateRequested.emit({ id: c.id, title, runCostThreshold: parsedThreshold })
  }

  protected onEditKeydown(event: KeyboardEvent): void {
    if (event.key === 'Enter') {
      event.preventDefault()
      this.commitEdit()
    } else if (event.key === 'Escape') {
      event.preventDefault()
      this.cancelEdit()
    }
  }

  /** Technical logs visibility: a user preference (My profile), shown by default. */
  protected readonly showTechnical: Signal<boolean> = this.preferences.showTechnical

  readonly showToolCallsOverride = input(true)
  protected readonly showToolCalls = computed(() => this.showToolCallsOverride())

  /** Streaming assistant text assembled from TextChunkEvent during a RUNNING turn. */
  protected readonly streamingText = signal('')

  /** Markdown-rendered SafeHtml of the streaming text — updated on every chunk. */
  protected readonly streamingHtml = computed<SafeHtml>(() => {
    const text = this.streamingText()
    if (!text) return ''
    return this.renderMarkdown(text)
  })

  /** True when the message text targets the namespace exchange (previewed on the chips). */
  protected readonly namespaceTargeted = computed(() =>
    isNamespaceTargeted(this.inputValue(), this.exchangeState.canWriteNamespace())
  )

  /** Ids of the tool calls the user expanded (collapsed by default). */
  protected readonly collapsedTools = signal<Set<string>>(new Set())

  /** Ids of the tool groups the user expanded (collapsed by default). */
  protected readonly expandedToolGroups = signal<Set<string>>(new Set())

  /**
   * Whether the user is currently scrolled to (or near) the bottom of the messages area.
   * When true, new content triggers automatic scroll-to-bottom (magnetic behaviour).
   * Flips to false as soon as the user scrolls up past the threshold.
   */
  protected readonly isAtBottom = signal(true)

  /** Listener cleanup function registered on the messages container. */
  private scrollListenerCleanup: (() => void) | null = null

  constructor() {
    // A reply is kept as the case's draft (#1812): leaving loses nothing, so it is not an unsent draft to ask about (#1788).
    // The reply typed and not sent is the draft of its case, until it is sent.
    effect(() => this.drafts.save(this._activeCaseId(), this.inputValue()))
    // A re-run cuts what followed the message it replaces out of the conversation: a comment waiting on one of those
    // answers has nothing left to be about (the server refuses it), so it leaves the composer. A comment on a message
    // not loaded yet stays: the stream may still be replaying the case.
    effect(() => {
      const events = this.events()
      const conversation = new Set(this.effectiveEvents().map((event) => event.id))
      untracked(() => {
        const loaded = new Set(events.map((event) => event.id))
        const current = this.annotations()
        const left = current.filter(
          (annotation) => !loaded.has(annotation.eventId) || conversation.has(annotation.eventId)
        )
        if (left.length !== current.length) this.annotations.set(left)
      })
    })
    this.autocomplete.init(this.namespaceId)
    this.autocomplete.enableEffortCommand(() => this.canChangeEffort())
    this.autocomplete.enableModelCommand(
      () => this.canChangeEffort(),
      () => this.modelChoiceList()
    )
    // While the agent runs, /btw is the only thing the composer accepts, and the only command it suggests.
    this.autocomplete.enableBtwCommand(() => this.isRunning())
    // `#` lists what the agent reaches through its exchange tools: the namespace and this case.
    this.autocomplete.enableFileMentions(() => ({ namespaceId: this.namespaceId, caseId: this.caseId }))
    // `@` also lists the people of a shared case: mentioning one is text for the team, not a call to an agent.
    this.autocomplete.enableMemberMentions(() => this.mentionableMembers())
    // `@all` heads the people of that list: it notifies every other member of the case.
    this.autocomplete.enableEveryoneMention(() => this.everyone())

    // Restore focus to the composer whenever we return to an interactive state,
    // but only when the user has no active text selection (avoid clearing copy intent)
    // and only when the inline header editor is not open (isEditing). Checking isEditing
    // inside the microtask covers the case where an edit is started after the callback
    // was scheduled (e.g. AgentFinishedEvent arrives while the user opens the editor).
    effect(() => {
      if (this.isRunning() || this.isTerminal()) return
      queueMicrotask(() => {
        if (this.isEditing()) return
        // A message being edited keeps the focus the editor took.
        if (this.activeEditId() !== null) return
        if (hasActiveSelection()) return
        // Nor is a comment on a passage being written.
        if (this.annotator()?.isWriting()) return
        // A pending question takes the focus instead (see the effect below).
        if (this.pendingQuestionId()) return
        this.composerInput()?.nativeElement.focus()
      })
    })

    // Move keyboard focus to the answer controls of a pending question (first option, or the
    // text input), once they are rendered and enabled. See focusQuestionControls for the guards.
    effect(() => {
      const questionId = this.pendingQuestionId()
      if (!questionId || this.isRunning()) return
      afterNextRender(() => this.focusQuestionControls(questionId), { injector: this.injector })
    })

    // The run cost state follows the case on display, its edit rights and whether it runs.
    effect(() => {
      const running = this.isRunning() || this.caseStatus() === 'RUNNING'
      this.runCost.bind(this._activeCaseId() || null, this.canAttach(), running)
    })

    // The count of changed files follows the case on display, and is read again when the drawer closes.
    effect(() => this.gitChanges.bind(this._activeCaseId() || null, this.exchangeOpen()))

    // A run reaching its cost threshold is a request to the user: move the focus to its first action, once per pause
    // (rising edge), under the same guards as a pending question.
    let wasPaused = false
    effect(() => {
      const paused = this.runCost.paused()
      const appeared = paused && !wasPaused
      const resolved = !paused && wasPaused
      wasPaused = paused
      if (appeared) afterNextRender(() => this.focusCostPauseControls(), { injector: this.injector })
      // The textarea comes back with the draft it had: size it to that draft again.
      if (resolved) afterNextRender(() => this.resizeComposer(), { injector: this.injector })
    })

    // Keep the composer sized to its current content, including after a message is sent
    // or an autocomplete selection changes the input programmatically.
    effect(() => {
      this.inputValue()
      queueMicrotask(() => this.resizeComposer())
    })

    // Auto-scroll to bottom whenever the timeline or streaming text changes,
    // but only when the user is already at the bottom (magnetic behaviour).
    // Skip when the user has an active text selection to avoid disrupting copy intent.
    effect(() => {
      this.timeline()
      this.streamingText()

      if (this.isAtBottom()) {
        queueMicrotask(() => {
          if (hasActiveSelection()) return
          this.scrollToBottom()
        })
      }
    })

    // Register DOM-dependent behaviour after the first render.
    afterNextRender(() => {
      this.attachScrollListener()
      this.resizeComposer()
    })
  }

  /**
   * Static timeline derived from persisted events only — does NOT depend on streamingText.
   * Splitting from `timeline` avoids rebuilding the full reconciliation on every TextChunkEvent
   * during a streaming turn (dozens per second).
   *
   * Two-pass approach:
   * 1. Build a complete ToolCall map (request merged with its response)
   * 2. Walk events in order to emit timeline items, deduplicating tool entries
   *    so TOOL_RESPONSE doesn't create a second item — it's already merged.
   */
  protected readonly delegations = computed(() => buildDelegations(this.conversationEvents()))

  /**
   * What each agent turn cost, keyed by the id of its `AgentFinishedEvent`.
   *
   * Keyed on `events()` alone, like [delegations]: the timeline also depends on the technical-log
   * and tool-call toggles, and walking the whole stream again on every flip of a checkbox buys
   * nothing.
   *
   * Computed on the whole log, not on the effective conversation: what a re-run replaced was spent all the
   * same, so the running total of a turn counts it.
   */
  private readonly turnMetrics = computed(() => buildTurnMetrics(this.events()))

  /** How full the model's context window is after the latest turn that reported it, for the usage strip. */
  protected readonly contextUsage = computed(() => latestContextUsage(this.events()))

  /**
   * What the agent is doing right now — shown in place of a spinner while the turn runs.
   * Derived from the event stream and from the delegation pairing above, so it follows the turn
   * without any extra bookkeeping.
   */
  protected readonly activity = computed<AgentActivity>(() =>
    describeAgentActivity(this.conversationEvents(), this.delegations())
  )

  private readonly baseTimeline = computed<TimelineItem[]>(() => {
    const allEvents = this.conversationEvents()
    const pendingRerun = this.pendingRerun()
    const showTechnical = this.showTechnical()
    const showToolCalls = this.showToolCalls()
    const delegations = this.delegations()

    // Identify the last CaseStatusEvent so that only it may emit a terminal notice.
    // A superseded KILLED/ERROR status is a historical fact, not the current state,
    // and must not assert a false "Execution was killed" banner to the user.
    let lastCaseStatusEventId: string | null = null
    for (let i = allEvents.length - 1; i >= 0; i--) {
      if (allEvents[i]?.type === 'CaseStatusEvent') {
        lastCaseStatusEventId = allEvents[i]!.id
        break
      }
    }

    // Pass 1: build complete tool call map (request + optional response)
    const toolCallMap = new Map<string, ToolCall>()
    for (const e of allEvents) {
      if (e.type === 'ToolRequestEvent') {
        const req = e as ToolRequestEvent
        const requestId = req.toolRequestId ?? e.id
        const existing = toolCallMap.get(requestId)
        toolCallMap.set(requestId, {
          requestId,
          toolName: req.toolName ?? 'unknown',
          args: req.args ?? null,
          timestamp: req.timestamp ?? existing?.timestamp,
          response: existing?.response,
          enrichmentPhases: (req as ToolRequestEvent).enrichmentPhases ?? null,
        })
      } else if (e.type === 'ToolResponseEvent') {
        const res = e as ToolResponseEvent
        const requestId = res.toolRequestId ?? e.id
        const existing = toolCallMap.get(requestId)
        toolCallMap.set(requestId, {
          requestId,
          toolName: existing?.toolName ?? res.toolName ?? 'unknown',
          args: existing?.args ?? null,
          timestamp: existing?.timestamp,
          response: res,
          enrichmentPhases: existing?.enrichmentPhases ?? null,
        })
      }
    }

    const turnMetrics = this.turnMetrics()

    // The Open actions of the exchange files a call wrote: read once here, not parsed by the template on every check.
    for (const call of toolCallMap.values()) {
      call.writtenFiles = writtenExchangeFiles(call.toolName, call.args, call.response?.success)
    }

    const items: TimelineItem[] = []
    const seenToolIds = new Set<string>()
    const emittedDelegationIds = new Set<string>()
    // One integration failure is warned once per agent run of a message — delegates included — and again by a
    // resume, and the events are persisted, so the copies also come back on every reload. The first warning of
    // a turn carries everything the user needs; the identical ones until their next message are dropped.
    const warningsThisTurn = new Set<string>()
    // Track the last role to detect group boundaries (consecutive same-role messages).
    // Any non-message item (tool call, technical event) resets the group.
    let lastMessageRole: string | null = null
    // Index of the agent message the current turn's footer belongs to, if the turn produced one.
    let lastAgentMessageIndex: number | null = null
    for (const e of allEvents) {
      // A run opening closes whatever the previous one left behind: a turn killed mid-flight emits
      // no finished event, and without this its answer would still be waiting to receive the next
      // turn's figures.
      if (e.type === 'AgentRunningEvent') lastAgentMessageIndex = null
      if (e.type === 'AgentFinishedEvent') {
        const metrics = turnMetrics.get(e.id)
        const item = lastAgentMessageIndex === null ? undefined : items[lastAgentMessageIndex]
        // A turn that answered nothing — interrupted, or pure tool calls — has no message to carry
        // its figures. They stay in the usage panel rather than being moved onto someone else's answer.
        if (metrics && item?.kind === 'message') item.metrics = metrics
        lastAgentMessageIndex = null
      }
      if (e.type === 'MessageEvent') {
        const msg = e as CaseMessageEvent
        const role = msg.actor.role
        // The message that gave an agent the floor is a marker of the room, not a bubble: it breaks the group of
        // messages around it, and opens the turn of the agent like any user message that starts one.
        const handRaise = handRaiseContextOf(msg)
        if (handRaise) {
          lastMessageRole = null
          warningsThisTurn.clear()
          lastAgentMessageIndex = null
          items.push({ kind: 'handoff', eventId: e.id, event: msg, handRaise })
          continue
        }
        const author = `${role}:${msg.actor.id}`
        const isFirstInGroup = author !== lastMessageRole
        lastMessageRole = author
        // A new user message opens a turn: a failure that persists is worth warning about again,
        // and no answer from before it may still collect figures.
        if (role === 'USER' && msg.startsAgentTurn !== false) {
          warningsThisTurn.clear()
          lastAgentMessageIndex = null
        }
        // The message being re-run shows the text that was sent: its cached markdown is the one of the original.
        const isPending = pendingRerun?.targetId === e.id
        items.push({
          kind: 'message',
          event: msg,
          html: isPending ? this.pendingHtml() : (this.messageHtmlCache.get(e.id) ?? ''),
          files: role === 'USER' ? splitAttachmentMentions(this.extractText(msg)).files : [],
          annotations: role === 'USER' ? annotationsOf(msg) : [],
          isFirstInGroup,
          isLastInGroup: false,
          pending: isPending,
        })
        if (role === 'AGENT') lastAgentMessageIndex = items.length - 1
      } else if (e.type === 'ToolRequestEvent' || e.type === 'ToolResponseEvent') {
        const requestId = e.toolRequestId ?? e.id
        if (!seenToolIds.has(requestId)) {
          seenToolIds.add(requestId)
          const call = toolCallMap.get(requestId)!
          if (isCorrelatedDelegateTool(call.toolName, requestId, call.response, delegations)) {
            for (const delegation of delegations.filter((candidate) => candidate.toolRequestId === requestId)) {
              if (!emittedDelegationIds.has(delegation.delegationId)) {
                emittedDelegationIds.add(delegation.delegationId)
                items.push({ kind: 'delegation', delegation })
              }
            }
          } else if (showToolCalls) {
            items.push({ kind: 'tool', call })
          }
        }
        lastMessageRole = null
      } else if (e.type === 'SubCaseStartedEvent') {
        const delegation = delegations.find((candidate) => candidate.delegationId === e.delegationId)
        if (delegation && !emittedDelegationIds.has(delegation.delegationId)) {
          emittedDelegationIds.add(delegation.delegationId)
          items.push({ kind: 'delegation', delegation })
        }
        lastMessageRole = null
      } else if (e.type === 'SubCaseFinishedEvent') {
        // The corresponding Started event owns the single visual card.
      } else if (e.type === 'QuestionEvent') {
        const qe = e as QuestionEvent
        // A question is answered when a legitimate AnswerEvent exists in the stream (same rule as the backend).
        items.push({ kind: 'question', event: qe, answer: findLegitimateAnswer(qe, allEvents) })
      } else if (e.type === 'AgentFinishedEvent' && (e as AgentFinishedEvent).maxIterationsReached != null) {
        // Not a diagnostic: the run stopped before finishing, and only the user can let it continue.
        items.push({ kind: 'notice', notice: this.toIterationLimitNotice(e as AgentFinishedEvent), eventId: e.id })
        lastMessageRole = null
      } else if (e.type === 'WarnEvent') {
        // Not a diagnostic either: a warning tells the user something they must know about their run
        // (an integration that failed to load, an agent not found), whatever the technical logs preference.
        const warning = e as WarnEvent
        if (!warningsThisTurn.has(warning.message)) {
          warningsThisTurn.add(warning.message)
          items.push({ kind: 'notice', notice: this.toWarningNotice(warning), eventId: e.id })
          lastMessageRole = null
        }
      } else if (showTechnical && !this.isEventConsumedElsewhere(e)) {
        // The other execution notices and the generic fallback are diagnostics: keep them entirely
        // behind the technical toggle, while dedicated conversation/tool renderers stay visible.
        const notice = this.toExecutionNotice(e, lastCaseStatusEventId)
        if (notice) {
          items.push({ kind: 'notice', notice, eventId: e.id })
        } else {
          // Every event not already represented elsewhere remains inspectable in technical mode.
          items.push({ kind: 'technical', item: this.toTechnicalItem(e), eventId: e.id })
        }
        lastMessageRole = null
      }
    }

    for (let index = 0; index < items.length; index++) {
      const item = items[index]
      if (item?.kind !== 'message') continue
      const next = items[index + 1]
      item.isLastInGroup = next?.kind !== 'message' || next.isFirstInGroup
    }

    return groupToolCalls(items)
  })

  /** Id of the latest run stopped at its iteration limit, while no user message has followed it. */
  protected readonly continuableStopId = computed<string | null>(() => {
    const events = this.conversationEvents()
    for (let i = events.length - 1; i >= 0; i--) {
      const e = events[i]
      if (e?.type === 'MessageEvent' && e.actor.role === 'USER' && (e as CaseMessageEvent).startsAgentTurn !== false)
        return null
      if (e?.type === 'AgentFinishedEvent') return (e as AgentFinishedEvent).maxIterationsReached != null ? e.id : null
    }
    return null
  })

  /** Questions answered through a configuration card: see {@link configChangeQuestionIds}. */
  protected readonly configChangeQuestionIds = computed(() => configChangeQuestionIds(this.conversationEvents()))

  /** Final timeline: base + trailing streaming assistant bubble during a RUNNING turn. */
  protected readonly timeline = computed<TimelineItem[]>(() => {
    const base = this.baseTimeline()
    const streamingText = this.streamingText()
    if (streamingText.trim().length === 0) return base
    return [...base, { kind: 'streaming' }]
  })

  /**
   * Id of the latest unanswered, non-OAuth question (the one whose answer controls get focus).
   * OAuth questions are excluded: their popup flow must start from an explicit click.
   */
  protected readonly pendingQuestionId = computed<string | null>(() => {
    const items = this.baseTimeline()
    for (let i = items.length - 1; i >= 0; i--) {
      const item = items[i]
      if (item?.kind === 'question' && !item.answer && item.event.questionType !== 'OAUTH_AUTHORIZE') {
        return item.event.id
      }
    }
    return null
  })

  protected readonly questionElementId = questionElementId

  /** Id of the signed-in user (loaded by the case shell), to tell their turns from a collaborator's. */
  protected readonly currentUserId = computed(() => this.userState.currentUser()?.id ?? null)

  /** Label above a turn: 'You' for the current user, the sender's name for anyone else. */
  protected actorLabel(actor: Actor): string {
    return senderLabel(actor, this.currentUserId(), this.memberLabels())
  }

  /** Role label of an answer bubble, by the same rule as a message. */
  protected answerLabel(answer: AnswerEvent): string {
    return this.actorLabel(answer.actor)
  }

  /** Whether a turn is a teammate's: another human than the current user. Shown on the left, like an agent's. */
  protected isTeammate(actor: Actor): boolean {
    return isTeammateOf(actor, this.currentUserId())
  }

  /** Whether the author of a turn is a guest of the case (per the member list), whoever is looking. */
  protected isGuestAuthor(actor: Actor): boolean {
    return actor.role === 'USER' && !!actor.id && this.guestIds().has(actor.id.toLowerCase())
  }

  /** The colour of a teammate's turn: the one of their avatar in the header, from the same id. Null for anyone else. */
  /**
   * The colour of a human's turn: the one of their avatar in the header, from the same id. Null for an agent or an
   * actor without id. Only a teammate's turn uses it for its border and name (see `.case-chat__turn--teammate`).
   */
  protected authorHue(actor: Actor): number | null {
    return actor.role === 'USER' && actor.id ? hueOf(actor.id) : null
  }

  /**
   * Whether a message is a plain message to the team: a human message that does not start an agent turn (HUMAN mode of
   * a shared case), whoever wrote it. Nothing runs from it, so it has no re-run, edit or rewind.
   */
  protected isTeamMessage(message: CaseMessageEvent): boolean {
    return message.actor.role === 'USER' && message.startsAgentTurn === false
  }

  /** Whether a file a message carries is an image, shown as a thumbnail rather than a chip. */
  protected isImage(file: MentionedFile): boolean {
    return isImageFile(file.name)
  }

  /**
   * Whether the buttons are offered under a message: not under a teammate's turn, nor under a message to the team,
   * except the user's own message to the team, which can be copied and deleted (nothing runs from it, so it has no
   * re-run, edit or rewind: see [canEditMessage] and [canRewindMessage]).
   */
  protected hasMessageActions(message: CaseMessageEvent): boolean {
    return (
      !this.isTeammate(message.actor) &&
      (!this.isTeamMessage(message) || isAuthorOf(message.actor, this.currentUserId())) &&
      !this.isHandoffMessage(message)
    )
  }

  /** Initials of the author of a human turn: of their name in the member list, else of the name the event carries. */
  protected authorInitials(actor: Actor): string {
    const label = this.memberLabels().get(actor.id?.toLowerCase() ?? '') || actor.displayName || ''
    return initialsOf(label) || '?'
  }

  /** The Gravatar of a teammate, when they have one. */
  protected teammateAvatar(actor: Actor): string | null {
    return this.memberAvatars().get(actor.id?.toLowerCase() ?? '') ?? null
  }

  /**
   * Focus the first enabled control (option button, or text input for FREE_TEXT) of a pending
   * question. Deliberately non-intrusive: does nothing when the user is selecting text, or is
   * typing in another field (a non-empty composer draft included).
   */
  private focusQuestionControls(questionId: string): void {
    if (!this.mayMoveFocus()) return
    const target = this.messagesContainer()?.nativeElement.querySelector<HTMLElement>(
      `[data-question-controls="${questionId}"] button:not(:disabled), [data-question-controls="${questionId}"] input:not(:disabled)`
    )
    target?.focus()
  }

  /** Focus the first enabled action of the cost pause card, under the guards of {@link mayMoveFocus}. */
  private focusCostPauseControls(): void {
    if (!this.mayMoveFocus()) return
    this.host.nativeElement.querySelector<HTMLElement>('[data-cost-pause-controls] button:not(:disabled)')?.focus()
  }

  /**
   * Whether a request to the user may take the keyboard focus: not while the user is selecting text, nor typing in
   * another field (a non-empty composer draft included).
   */
  private mayMoveFocus(): boolean {
    if (hasActiveSelection()) return false
    const active = document.activeElement
    const composer = this.composerInput()?.nativeElement
    const inOtherField =
      (active instanceof HTMLInputElement ||
        active instanceof HTMLTextAreaElement ||
        active instanceof HTMLSelectElement) &&
      (active !== composer || composer.value.trim().length > 0)
    return !inOtherField
  }

  protected trackTimelineItem(_index: number, item: TimelineItem): string {
    switch (item.kind) {
      case 'message':
        return item.event.id
      case 'tool':
        // Same key as the group that starts with this call, so the entry survives the second call joining it.
        return toolRunKey(item.call.requestId)
      case 'toolGroup':
        return item.groupId
      case 'technical':
      case 'notice':
      case 'handoff':
        return item.eventId
      case 'streaming':
        return 'streaming'
      case 'question':
        return `question-${item.event.id}`
      case 'delegation':
        return `delegation-${item.delegation.delegationId}`
    }
  }

  /** Exposed so the template can check if the OAuth panel should be suppressed after popup opens. */
  protected readonly oauthPendingQuestion = this.oauthService.pendingQuestion

  /** Called by question-panel when the user cancels a non-OAuth question. */
  protected onQuestionCancelled(): void {
    // For OAUTH_AUTHORIZE, cancelRequest() was already called inside the panel.
    // Nothing else to do here for non-OAuth types (no backend call needed for cancel).
  }

  /**
   * Called by question-panel when the user submits a non-OAuth answer.
   * Posts to POST /api/cases/{caseId}/messages with answerToEventId.
   */
  protected onQuestionAnswered(questionEvent: QuestionEvent, answer: string): void {
    // The controls are disabled while running; this also blocks a double submit.
    if (this.isRunning()) return
    this.isRunning.set(true)
    this.http
      .post(`${this.config.basePath}/api/cases/${this.caseId}/messages`, {
        content: answer,
        answerToEventId: questionEvent.id,
      })
      .subscribe({
        error: (err) => {
          console.error('[CaseChat] Failed to post answer', err)
          this.isRunning.set(false)
        },
      })
  }

  protected get canSend(): boolean {
    const recipient = this.recipient()
    // `/off` alone has nothing left to send once the command is removed.
    const offOnly =
      recipient.kind === 'team' && recipient.reason === 'off' && !stripOffPrefix(this.inputValue().trim()).trim()
    return (
      (!!this.inputValue().trim() ||
        this.attachments.hasAttachments() ||
        this.referencedFiles().length > 0 ||
        this.annotations().length > 0) &&
      !(
        offOnly &&
        !this.attachments.hasAttachments() &&
        this.referencedFiles().length === 0 &&
        this.annotations().length === 0
      ) &&
      (!this.isRunning() || (this.roomChat() && recipient.kind === 'team')) &&
      // Only a confirmed deletion closes the composer: a dead stream alone may just be a backend
      // restarting, and a message posted then still reaches a healthy case.
      !this.composerClosed() &&
      !this.attachments.isUploading() &&
      !this.voice.isBusy()
    )
  }

  /** The mic is usable under the conditions that enable the textarea, and while no recording is under way. */
  protected get canRecord(): boolean {
    return (
      !this.isGuest() &&
      !this.isRunning() &&
      !this.composerClosed() &&
      !this.attachments.isUploading() &&
      !this.submitting &&
      !this.voice.isBusy()
    )
  }

  /** Asks for the microphone, then records until the user sends or cancels (or the length limit sends). */
  protected startRecording(): void {
    if (!this.canRecord) return
    void this.voice.start(this.caseId, {
      // The recording is uploaded and transcribed before the agent sees it: the case goes running like on a
      // normal send, so the activity indicator behaves the same.
      onSending: () => {
        this.isRunning.set(true)
        this.streamingText.set('')
      },
      onSendFailed: () => this.isRunning.set(false),
      // The message and the agent turn come through the event stream.
      onSent: () => undefined,
    })
  }

  protected sendRecording(): void {
    void this.voice.stopAndSend()
  }

  protected cancelRecording(): void {
    this.voice.cancel()
    // The recording bar leaves: the focus goes back to the textarea, once it is shown again.
    afterNextRender(() => this.composerInput()?.nativeElement.focus(), { injector: this.injector })
  }

  /** The send button of the action bar: while recording it sends the recording, otherwise the typed message. */
  protected onSendClick(): void {
    if (this.voice.isRecording()) {
      this.sendRecording()
    } else {
      void this.submit()
    }
  }

  /** A recording can be sent as soon as it runs; the typed message follows the usual rules. */
  protected get canSendNow(): boolean {
    return this.voice.isRecording() || this.canSend
  }

  /** Something is ready to be sent: typed text, staged or referenced files, comments, or a recording. */
  private readonly hasDraft = computed(
    () =>
      !!this.inputValue().trim() ||
      this.attachments.hasAttachments() ||
      this.referencedFiles().length > 0 ||
      this.annotations().length > 0 ||
      this.voice.isRecording()
  )

  /**
   * What the one primary button of the toolbar does. Outside a room nothing but `/btw` (sent with Enter) can be sent
   * while an agent runs, so it is Stop. In a room the people can still be messaged: it is Send as soon as something is
   * ready, Stop otherwise. A guest never gets Stop.
   */
  protected readonly primaryAction = computed<ComposerPrimaryAction>(() => {
    if (!this.isRunning() || this.isGuest()) return 'send'
    return this.roomChat() && this.hasDraft() ? 'send' : 'stop'
  })

  /** `Interrupt` is the name the stop control has always had. */
  protected readonly primaryTitle = computed(() =>
    this.primaryAction() === 'stop' ? 'Interrupt' : this.voice.isRecording() ? 'Send voice message' : 'Send'
  )

  protected onPrimaryAction(): void {
    if (this.primaryAction() === 'stop') this.interrupt()
    else this.onSendClick()
  }

  /** The mic of the toolbar: absent for a guest or without voice, Cancel while recording. */
  protected readonly micControl = computed<ComposerMicControl | null>(() => {
    if (this.isGuest() || !this.voiceCapability.available()) return null
    return this.voice.isRecording() ? 'cancel' : 'record'
  })

  protected onMicAction(): void {
    if (this.voice.isRecording()) this.cancelRecording()
    else this.startRecording()
  }

  /** Short placeholders: the hints live in the status line. In a room, the placeholder says who the message reaches. */
  protected readonly placeholder = computed(() => {
    if (this.isGuest()) return 'Message the people of this case…'
    const recipient = this.recipient()
    if (recipient.kind === 'agent') return `Message @${recipient.agentName}…`
    if (recipient.kind === 'team' && recipient.reason === 'running') {
      return 'Message the team — the agent reads it next turn…'
    }
    if (recipient.kind === 'team' && (recipient.reason === 'off' || recipient.reason === 'team-only')) {
      return 'Message the team…'
    }
    if (this.teamChat()) return 'Message the team…'
    if (this.roomChat()) return 'Message the room…'
    return 'Reply…'
  })

  /** The single state and hint above the composer. */
  protected readonly composerStatus = computed(() => {
    const error = this.sendError()
    const hands = this.handRaises()
    const firstHand = hands[0]
    const running = this.isRunning()
    const everyone = this.everyone()
    const recipient = this.recipient()
    return resolveComposerStatus({
      error: error ? { text: error, retryable: error === this.retryableError() } : null,
      // A /prompt command cannot be sent while a turn runs; every other message of a room goes to the team then.
      warning: recipient.kind === 'command' && running ? 'Wait for the agent to finish' : null,
      info: this.sendHint() || null,
      recording: this.voice.isRecording() ? { elapsedMs: this.voice.elapsedMs() } : null,
      // Informative only: the notice never blocks the send.
      broadcast: everyone && mentionsEveryone(this.inputValue()) ? { count: everyone.people.length } : null,
      activity: running ? this.activity() : null,
      raisedHand: firstHand ? { agentName: firstHand.agentName, count: hands.length } : null,
      guest: this.isGuest(),
      // roomChat includes teamChat: without this the room hint would always hide the team one.
      room: this.roomChat() && !this.teamChat(),
      team: this.teamChat(),
      defaultAgent: recipient.kind === 'agent',
      touch: this.isTouch(),
      enterKeyBehavior: this.preferences.enterKeyBehavior(),
    })
  })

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

  /** The recording of a voice message, when this message is one. */
  protected audioOf(event: CaseMessageEvent): AudioContent | undefined {
    return event.content?.find((part): part is AudioContent => (part as { type?: string }).type === 'Audio')
  }

  ngOnInit(): void {
    this.voiceCapability.load()
    this.aiModels
      .listAvailable(this.namespaceId)
      .pipe(
        tap((models) => {
          this.availableAiModels.set(models)
          this.availableModels.set(chatModelOptions(models))
        }),
        // The providers only tell whether the effort applies: the list is usable before they are known.
        switchMap((models) => this.aiModels.listProvidersOf(models)),
        takeUntilDestroyed(this.destroyRef)
      )
      .subscribe((providers) => this.modelProviders.set(providers))
    this.connectSse()
    this.loadMembers()
    this.loadInvitedAgents()
    // The agent a message reaches in a new room. `defer`: the generated client throws synchronously on a bare
    // Configuration, and the chat must never fail to open because of it.
    defer(() => this.defaultAgents.resolve(this.namespaceId))
      .pipe(
        catchError(() => of(null)),
        takeUntilDestroyed(this.destroyRef)
      )
      .subscribe((name) => this.defaultAgentName.set(name))

    // Re-initialise when the ?case query param changes (case-shell navigates with queryParams).
    this.route.queryParams.pipe(takeUntilDestroyed(this.destroyRef)).subscribe((params) => {
      const newCaseId = params['case'] as string
      // Another namespace: the shell re-creates the chat for it (this instance reads its namespace once), so this
      // one must never open a stream nor load members of a case it has the wrong namespace for.
      const paramNamespace = params['ns'] as string | undefined
      if (paramNamespace && paramNamespace !== this.namespaceId) return
      if (newCaseId && newCaseId !== this.caseId) {
        // The last keystrokes belong to the case they were typed in, even if the draft effect has not flushed yet.
        this.drafts.save(this.caseId, this.inputValue())
        this.caseId = newCaseId
        this._activeCaseId.set(newCaseId)
        // The new case is a plain conversation until its own members say otherwise.
        this.memberCount.set(0)
        this.memberDirectory.set([])
        this.invitedAgents.set([])
        this.reinitialise()
        this.loadMembers()
        this.loadInvitedAgents()
      }
    })
  }

  ngOnDestroy(): void {
    clearTimeout(this.copyAnnouncementTimer)
    this.drafts.save(this.caseId, this.inputValue())
    if (this.terminalCloseTimer !== null) {
      clearTimeout(this.terminalCloseTimer)
      this.terminalCloseTimer = null
    }
    this.eventSource?.close()
    if (this.exchangeRefreshTimer !== null) clearTimeout(this.exchangeRefreshTimer)
    this.scrollListenerCleanup?.()
  }

  // ---------------------------------------------------------------------------
  // Scroll management
  // ---------------------------------------------------------------------------

  /**
   * Attach a scroll listener to the messages container.
   * Updates `isAtBottom` as the user scrolls.
   * Called once after the first render.
   */
  private attachScrollListener(): void {
    const el = this.messagesContainer()?.nativeElement
    if (!el) return

    const onScroll = () => {
      const distanceFromBottom = el.scrollHeight - el.scrollTop - el.clientHeight
      this.isAtBottom.set(distanceFromBottom <= SCROLL_BOTTOM_THRESHOLD)
    }

    el.addEventListener('scroll', onScroll, { passive: true })
    this.scrollListenerCleanup = () => el.removeEventListener('scroll', onScroll)
  }

  /** Programmatically scroll the messages container to the very bottom. */
  protected scrollToBottom(): void {
    const el = this.messagesContainer()?.nativeElement
    if (!el) return
    el.scrollTop = el.scrollHeight
  }

  /**
   * Called by the floating "scroll to bottom" button.
   * Re-enables the magnetic behaviour and scrolls down.
   */
  protected onScrollToBottomClick(): void {
    this.isAtBottom.set(true)
    this.scrollToBottom()
  }

  // ---------------------------------------------------------------------------

  /**
   * Reopens a stream the browser gave up on, at the user's request. EventSource does not retry
   * after CLOSED, so a backend that has come back up needs this (or a page reload) to be seen.
   */
  protected retryStream(): void {
    this.dropCaseProbe()
    this.streamUnavailable.set(false)
    this.caseGone.set(false)
    this.eventSource?.close()
    this.connectSse()
  }

  /**
   * Asks the case itself whether it is still there, the only way to tell a refused stream from a
   * backend that is restarting.
   *
   * Deleting a case only marks it removed, and GET /api/cases/{id} still serves it (with
   * `removed: true`): that flag is the deletion, and a 404 the case being out of reach, by
   * absence or by permission. Either closes the composer; any other failure leaves it open.
   */
  private checkCaseStillExists(): void {
    this.dropCaseProbe()
    this.caseProbe = this.http
      .get<Case>(`${this.config.basePath}/api/cases/${this.caseId}`)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (found) => {
          if (found.removed) this.caseGone.set(true)
        },
        error: (err: unknown) => {
          if (err instanceof HttpErrorResponse && err.status === 404) this.caseGone.set(true)
        },
      })
  }

  /** A late answer about the previous case, or from before a Retry, must not close this composer. */
  private dropCaseProbe(): void {
    this.caseProbe?.unsubscribe()
    this.caseProbe = null
  }

  private connectSse(): void {
    const query = this.roomChat() ? '?includePreviousEvents=true&collaborative=true' : ''
    const url = `${this.config.basePath}/api/cases/${this.caseId}/events${query}`

    this.eventSource = this.zone.runOutsideAngular(() => new EventSource(url))
    const source = this.eventSource

    // BREAKING SSE protocol: every domain event uses the stable `case-event` channel.
    // The JSON payload's `type` field is the sole CaseEvent subtype discriminant.
    const handler = (msg: globalThis.MessageEvent<string>) => {
      if (this.eventSource !== source) return
      const sseEventName = (msg as unknown as { type?: string }).type
      const raw = msg.data

      try {
        const event = JSON.parse(raw) as CaseEvent
        this.zone.run(() => {
          // A deletion is not an event of the timeline: it tells which events left the history. It is never kept, and
          // never replayed (a stream opened later simply no longer carries the deleted events).
          if (event.type === 'MessageDeletedEvent') {
            this.removeEvents(event.deletedEventIds?.length ? event.deletedEventIds : [event.messageId])
            return
          }

          // Reconnection replays persisted history. The last event that tells whether the case runs
          // restores the running indicator after a transport error; older ones must not undo it.
          // This deliberately skips the terminal-close debounce the live branch applies: deciding on
          // the LAST telling event already collapses a replayed KILLED-then-IDLE burst, which is all
          // that debounce is for. Timeline rows, file refreshes and streamed text stay deduplicated.
          if (this.events().some((previous) => previous.id === event.id)) {
            const running = runningAfter(event)
            if (running !== null) {
              const latest = this.events().findLast((previous) => runningAfter(previous) !== null)
              if (latest?.id === event.id) this.isRunning.set(running)
            }
            return
          }

          // Pre-compute markdown HTML for MessageEvent before adding to signal.
          if (event.type === 'MessageEvent') {
            const msg = event as CaseMessageEvent
            const text = this.bodyOf(msg)
            if (!this.messageHtmlCache.has(event.id)) {
              this.messageHtmlCache.set(event.id, this.renderMarkdown(text))
            }
            if (msg.actor.role === 'AGENT') {
              this.caseState.notifyAgentMessageEvent(msg)
            } else {
              this.refreshFilesCarriedBy(msg)
            }
          }

          this.events.update((prev) => [...prev, event])
          this.trackSelectionRequest(event)

          // The server's own re-run message replaces the one on screen: nothing is pending any more, and the
          // effective conversation takes it from here.
          const rerunTarget = rerunTargetOf(event)
          if (rerunTarget !== null && rerunTarget === this.pendingRerun()?.targetId) {
            this.pendingRerun.set(null)
          }

          if (event.type === 'TextChunkEvent') {
            const chunk = (event as unknown as { chunk?: string }).chunk
            if (chunk) {
              this.streamingText.update((prev) => prev + chunk)
            }
            return
          }

          if (event.type === 'CaseUpdatedEvent') {
            const updated = event as CaseUpdatedEvent
            if (updated.title) {
              this.caseState.updateCaseTitle(event.caseId, updated.title)
            }
            return
          }

          if (event.type === 'CaseStatusEvent') {
            // Source of truth for running/terminal states.
            // Backend statuses: PENDING | RUNNING | IDLE | KILLED | ERROR
            const status = event.status as string
            // _sseStatus is last-writer-wins: the final frame in a replay batch wins,
            // so isTerminal (a computed from caseStatus) self-corrects automatically.
            this._sseStatus.set(status)
            // Sync the drawer list; usage refreshes separately on persisted AGENT messages.
            this.caseState.updateCaseStatus(event.caseId, status)

            // Non-terminal transitions apply immediately.
            if (status !== 'KILLED' && status !== 'ERROR') {
              // Cancel any pending terminal-close: a non-terminal frame supersedes it.
              if (this.terminalCloseTimer !== null) {
                clearTimeout(this.terminalCloseTimer)
                this.terminalCloseTimer = null
              }
              // One table, two call sites: the dedup branch above decides from the same function,
              // so a status added to it lands on both paths. An unrecognised status leaves isRunning
              // as it stands rather than unlocking the composer on a case that may be mid-run.
              const running = runningAfter(event)
              if (running !== null) {
                this.isRunning.set(running)
              }
              // End of turn: reset the streaming buffer. Keyed on IDLE rather than on "not running",
              // so adding a status to the table never silently changes what clears the buffer.
              if (status === 'IDLE') {
                this.streamingText.set('')
              }
            } else {
              // Terminal frame received. Debounce the irreversible close so a burst of
              // replayed status frames (e.g. KILLED then IDLE) collapses to the final value.
              // See TERMINAL_CLOSE_DEBOUNCE_MS for the rationale.
              if (this.terminalCloseTimer !== null) {
                clearTimeout(this.terminalCloseTimer)
              }
              this.terminalCloseTimer = setTimeout(() => {
                this.terminalCloseTimer = null
                // Re-read derived state: if a later IDLE frame arrived, isTerminal is false.
                if (this.isTerminal()) {
                  this.isRunning.set(false)
                  this.eventSource?.close()
                  this.eventSource = null
                }
              }, TERMINAL_CLOSE_DEBOUNCE_MS)
            }
            return
          }

          // A turn can change agent without the case changing status: a redirect, a command-queue
          // drain, a question resumption. The next agent being selected, then starting, means the
          // case still runs - see runningAfter, which mirrors the backend's own reader. Guarded on
          // the terminal state so a mid-history frame replayed on a killed case does not flash the
          // indicator before the debounced close fires.
          // No early return on purpose: this is a cross-cutting rule rather than a per-type branch,
          // and the branches below must keep running for the types they handle.
          if ((event.type === 'AgentRunningEvent' || event.type === 'AgentSelectedEvent') && !this.isTerminal()) {
            this.isRunning.set(true)
          }

          // AgentFinishedEvent ends the turn. A handoff emits one too, for the agent handing over;
          // the rule above restores the running state when the next agent is selected.
          if (event.type === 'AgentFinishedEvent') {
            this.isRunning.set(false)
            // End-of-turn: reset streaming buffer.
            this.streamingText.set('')
            // Safety net: refresh both scopes at end-of-turn ONLY if a tool ran (covers a mutation the
            // per-op regex may have missed); pure-conversation turns skip the manifest fetch.
            if (this.anyToolResponseThisTurn) {
              this.exchangeState.refreshManifest()
            }
            this.anyToolResponseThisTurn = false
            return
          }

          if (event.type === 'ToolResponseEvent') {
            this.anyToolResponseThisTurn = true
            // The agent mutated the exchange filesystem → refresh the affected scope's drawer + badge live.
            const mutatedScope = exchangeMutationScope((event as ToolResponseEvent).toolName)
            if (mutatedScope === 'case') {
              this.exchangeState.refreshCase()
            } else if (mutatedScope === 'namespace') {
              this.exchangeState.refreshNamespace()
            } else if (mutatedScope === 'project') {
              this.exchangeState.refreshProject()
            } else if (mutatedScope === 'both') {
              this.exchangeState.refreshManifest()
            }
            return
          }

          if (event.type === 'QuestionEvent') {
            const qe = event as QuestionEvent
            if (qe.questionType === QuestionEventQuestionTypeEnum.OAUTH_AUTHORIZE) {
              // Delegate OAuth popup management to the service.
              // The panel is shown via the timeline (question kind) and the service
              // exposes pendingQuestion so the panel knows when to hide after popup opens.
              this.oauthService.setPendingQuestion(qe)
            }
            return
          }

          // For other events: don't force isRunning=true.
          // submit() sets isRunning=true, and we flip it back on AgentFinishedEvent.
        })
      } catch (err) {
        console.warn('[AgentOS SSE] failed to parse event data', {
          sseEventName,
          error: err,
          dataPreview: raw?.slice(0, 500),
        })
      }
    }

    const eventNames = [
      'MessageEvent',
      'case-event',
      'CaseStatusEvent',
      'CaseUpdatedEvent',
      'MessageDeletedEvent',
      'AgentSelectedEvent',
      'AgentRunningEvent',
      'AgentFinishedEvent',
      'ThinkingEvent',
      'TextChunkEvent',
      'ToolRequestEvent',
      'ToolResponseEvent',
      'ToolSelectedEvent',
      'PendingConfirmationEvent',
      'ConfirmationResolvedEvent',
      'ErrorEvent',
      'WarnEvent',
      'IntentionGeneratedEvent',
      'QuestionEvent',
      'AnswerEvent',
    ] as const

    // handle the different event names we see in the SSE stream
    for (const name of eventNames) {
      this.eventSource.addEventListener(name, handler)
    }

    // Who else has the case open: a frame of its own, not a case event, sent on the collaborative stream only.
    // Each frame is the whole list, so the last one is the truth; what a closed stream left is forgotten below.
    this.eventSource.addEventListener('case-presence', (msg: Event) => {
      if (this.eventSource !== source) return
      try {
        const { userIds } = JSON.parse((msg as globalThis.MessageEvent<string>).data) as { userIds?: string[] }
        this.zone.run(() => this.presentUserIds.set(Array.isArray(userIds) ? userIds : []))
      } catch (err) {
        console.warn('[AgentOS SSE] failed to parse presence data', err)
      }
    })

    // The hands the invited agents have up: a frame of its own too, the whole list each time (empty = none up), sent
    // on connect and whenever a hand goes up or down. The collaborative stream only.
    this.eventSource.addEventListener('case-hand-raises', (msg: Event) => {
      if (this.eventSource !== source) return
      try {
        const { handRaises } = JSON.parse((msg as globalThis.MessageEvent<string>).data) as {
          handRaises?: CaseHandRaise[]
        }
        this.zone.run(() => this.handRaises.set(Array.isArray(handRaises) ? handRaises : []))
      } catch (err) {
        console.warn('[AgentOS SSE] failed to parse hand raise data', err)
      }
    })

    this.eventSource.onerror = () => {
      if (this.eventSource !== source) return
      const closed = source.readyState === EVENT_SOURCE_CLOSED
      if (closed) console.warn('[AgentOS SSE] stream closed for case', this.caseId)
      this.zone.run(() => {
        this.isRunning.set(false)
        // Without a stream nobody can be said to be here: the next one opens with the list as it stands then.
        this.presentUserIds.set([])
        // Same for the raised hands: the next stream starts with a snapshot of the hands up at that moment.
        this.handRaises.set([])
        // Do not mark terminal on transport error: EventSource may reconnect.
        // CLOSED is the exception — the browser will not retry, so say the stream is gone
        // rather than leave a chat that silently never updates again.
        if (closed) {
          this.streamUnavailable.set(true)
          this.checkCaseStillExists()
        }
      })
    }
  }

  /** Whether any tool ran this turn — gates the end-of-turn exchange refresh (skips pure-chat turns). */
  private anyToolResponseThisTurn = false

  /** The exchanges that teammates' files were added to, waiting for their refresh (see [refreshFilesCarriedBy]). */
  private readonly exchangesToRefresh = new Set<'case' | 'namespace'>()
  private exchangeRefreshTimer: ReturnType<typeof setTimeout> | null = null

  /**
   * A message of someone else that carries uploaded files tells that they were just added to an exchange: the file
   * drawer and its count follow, without a reload. The author's own upload already refreshed their drawer.
   * Debounced, since a replayed history delivers all its messages at once.
   */
  private refreshFilesCarriedBy(message: CaseMessageEvent): void {
    if (isAuthorOf(message.actor, this.currentUserId())) return
    for (const file of splitAttachmentMentions(this.extractText(message)).files) {
      if (file.kind === 'attached') this.exchangesToRefresh.add(mentionScopeWord(file.scope))
    }
    if (this.exchangesToRefresh.size === 0 || this.exchangeRefreshTimer !== null) return
    this.exchangeRefreshTimer = setTimeout(() => {
      this.exchangeRefreshTimer = null
      const scopes = [...this.exchangesToRefresh]
      this.exchangesToRefresh.clear()
      if (scopes.includes('case')) this.exchangeState.refreshCase()
      if (scopes.includes('namespace')) this.exchangeState.refreshNamespace()
    }, EXCHANGE_REFRESH_DEBOUNCE_MS)
  }

  protected onInput(event: Event): void {
    const input = event.target as HTMLTextAreaElement
    this.autocomplete.onInput(input.value, this.inputValue)
    // The browser has already updated the textarea value when input fires, so measure
    // the actual element directly instead of relying on a later signal-effect cycle.
    this.resizeComposer(input)
  }

  /**
   * Grow to the content height and let the CSS max-height take over for long drafts.
   * Resetting to auto first also lets the textarea shrink after text is removed.
   */
  private resizeComposer(input = this.composerInput()?.nativeElement): void {
    if (!input) return

    input.style.height = 'auto'
    input.style.height = `${input.scrollHeight}px`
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
    // Escape closes the aside of a side question, once no dropdown is left to take it.
    if (event.key === 'Escape' && this.sideQuestions.visible()) {
      event.preventDefault()
      this.sideQuestions.dismiss()
      return
    }
    if (this.preferences.shouldSend(event)) {
      event.preventDefault()
      this.submit()
    }
  }

  /**
   * A paste in the composer: images are staged when files can be, and the text paste is never cancelled. The guard
   * must not be a `&&` expression in the template: a listener that returns `false` makes Angular cancel the event,
   * which refused every paste while the agent runs, when /btw is used (#1847).
   */
  protected onComposerPaste(event: ClipboardEvent): void {
    if (this.canStageFiles()) this.attachments.onPaste(event)
  }

  /** The same for a paste anywhere on the chat screen (see ComposerAttachmentsService.onDocumentPaste). */
  protected onDocumentPaste(event: ClipboardEvent): void {
    if (this.canStageFiles()) this.attachments.onDocumentPaste(event)
  }

  protected onPromptSelected(prompt: Prompt): void {
    this.autocomplete.onPromptSelected(prompt, this.promptAutocompleteRef, this.composerInput, this.inputValue)
  }

  protected onAgentSelected(agent: AgentConfig): void {
    this.selectedTeamAgent.set(agent.name)
    this.autocomplete.onAgentSelected(agent, this.agentAutocompleteRef, this.composerInput, this.inputValue)
  }

  protected onMemberMentioned(member: MemberMention): void {
    this.autocomplete.onMemberSelected(member, this.composerInput, this.inputValue)
  }

  protected onFileSelected(file: FileSuggestion): void {
    this.autocomplete.onFileSelected(file, this.fileAutocompleteRef, this.composerInput, this.inputValue)
  }

  protected closeFileAutocomplete(): void {
    this.autocomplete.closeFileSuggestions()
  }

  /**
   * A file was checked or unchecked in the drawer, whose checkboxes mirror [referencedFiles]: the chip follows.
   * Nothing is added on a terminal case (the checkbox then stays unchecked), but a file can always be removed.
   * The focus stays where it is, the drawer remains open for the next file.
   */
  protected onReferenceToggled(change: ExchangeReferenceToggle): void {
    if (!change.referenced) {
      this.removeReference(change.ref)
    } else if (!this.isTerminal()) {
      this.referencedFiles.update((current) => mergeFileReferences(current, [change.ref]))
    }
  }

  protected removeReference(ref: ExchangeFileRef): void {
    this.referencedFiles.update((current) => withoutFileReferences(current, [ref]))
  }

  // ---------------------------------------------------------------------------
  // Comments on passages of the messages
  // ---------------------------------------------------------------------------

  private annotationCounter = 0

  private newDraft(annotation: Omit<DraftAnnotation, 'id'>): DraftAnnotation {
    return { ...annotation, id: `annotation-${this.annotationCounter++}` }
  }

  /** A comment was written on a passage: it waits in the composer, with the others, for the next message. */
  protected onAnnotationAdded(annotation: Omit<DraftAnnotation, 'id'>): void {
    if (this.annotations().length >= MAX_ANNOTATIONS_PER_MESSAGE) return
    this.annotations.update((current) => [...current, this.newDraft(annotation)])
    queueMicrotask(() => this.composerInput()?.nativeElement.focus({ preventScroll: true }))
  }

  protected removeAnnotation(id: string): void {
    this.annotations.update((current) => current.filter((annotation) => annotation.id !== id))
  }

  /** Shows in the conversation the passage of a comment waiting in the composer. */
  protected revealAnnotation(annotation: DraftAnnotation): void {
    this.annotator()?.reveal(annotation.eventId, annotation.quote, annotation.from, annotation.to)
  }

  /** Shows in the conversation the passage of a comment that a sent message carries. */
  protected revealSentAnnotation(annotation: Annotation): void {
    this.annotator()?.reveal(annotation.eventId, annotation.quote)
  }

  /** [removed] leave the composer (the comments that went with a message); the ones added meanwhile stay. */
  private removeAnnotations(removed: DraftAnnotation[]): void {
    if (!removed.length) return
    const ids = new Set(removed.map((annotation) => annotation.id))
    this.annotations.update((current) => current.filter((annotation) => !ids.has(annotation.id)))
  }

  /**
   * The comments of [annotations] about a message that is loaded but no longer part of the conversation (cut out by a
   * re-run): the rule of the effect that prunes the composer, checked again right before a post. A comment on a
   * message not loaded is kept: the stream may still be replaying the case (after a rewind, for one), and the server
   * says why if it refuses it.
   */
  private staleAnnotations(annotations: DraftAnnotation[]): DraftAnnotation[] {
    if (!annotations.length) return []
    const loaded = new Set(this.events().map((event) => event.id))
    const conversation = new Set(this.effectiveEvents().map((event) => event.id))
    return annotations.filter((annotation) => loaded.has(annotation.eventId) && !conversation.has(annotation.eventId))
  }

  protected closeSlashAutocomplete(): void {
    this.autocomplete.slashSuggestions.set([])
  }

  /**
   * Whether the case-level effort and model can be changed now: they are saved through the loaded case list (a case
   * opened through namespace access only is not in it), and a run reads them at its start. In a shared case they are
   * the settings of the agent being addressed, so they can be changed only while the message addresses one.
   */
  private canChangeEffort(): boolean {
    // Not while the agent runs: nothing but /btw is accepted then, and a run reads the effort at its start.
    return (
      !!this.activeCase() &&
      !this.isTerminal() &&
      !this.isRunning() &&
      (!this.roomChat() || !!this.recipientAgentName())
    )
  }

  /** In a room the model and effort chip follows the recipient: it is inert while the message goes to the team. */
  protected readonly settingsAwaitAgent = computed(() => this.roomChat() && this.recipient().kind !== 'agent')

  /** Why the model and effort chip is inert while it awaits an agent; null for a guest, who cannot address one. */
  protected readonly settingsHint = computed(() =>
    this.settingsAwaitAgent() && !this.isGuest()
      ? 'Choose an agent in the recipient pill, or address one with @, to change its model or effort'
      : null
  )

  /** The agent of the last agent selection of the conversation, which a message without mention reaches in a solo case. */
  private readonly lastSelectedAgent = computed(
    () =>
      this.effectiveEvents().findLast((event): event is AgentSelectedEvent => event.type === 'AgentSelectedEvent')
        ?.agentName ?? null
  )

  /**
   * The agent the next message reaches, in the order of the server (`CaseServiceImpl.selectAgent`): in a room or for a
   * guest the agent addressed, else the one a typed leading `@mention` names, else the last one selected; null when
   * none is known, which the server reads as the namespace default agent.
   */
  private readonly nextAgentName = computed(() =>
    this.roomChat() || this.isGuest()
      ? this.recipientAgentName()
      : (leadingMentionOf(this.inputValue()) ?? this.lastSelectedAgent())
  )

  /**
   * The model and the effort the next message will run with, as the server resolves them for that agent and the choices
   * of the case; null while unknown, and where the chip is inert (a shared case waiting for an agent, a guest).
   */
  protected readonly effectiveSettings = this.effectiveSettingsState.follow(
    computed(() => {
      const activeCase = this.activeCase()
      if (!activeCase || this.settingsAwaitAgent() || this.isGuest()) return null
      return {
        namespaceId: this.namespaceId,
        agentName: this.nextAgentName(),
        modelName: activeCase.modelName ?? null,
        reasoningEffort: activeCase.reasoningEffort ?? null,
      }
    })
  )

  protected closeEffortAutocomplete(): void {
    this.autocomplete.effortSuggestions.set([])
  }

  /** Apply the level picked after /effort (or with the chip), and remove the command, only it, from the composer. */
  protected onEffortSelected(option: EffortOption): void {
    this.autocomplete.effortSuggestions.set([])
    if (!this.canChangeEffort()) return
    this.removeSettingsCommand()
    this.caseState
      .setReasoningEffort(this.caseId, option.effort)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        error: (err) => console.error('[CaseChat] Failed to set the reasoning effort', err),
      })
  }

  /** Apply the model picked after /model (null = back to each agent's own), and remove the command from the composer. */
  protected onModelSelected(choice: ModelChoice): void {
    this.autocomplete.modelSuggestions.set([])
    if (!this.canChangeEffort()) return
    this.removeSettingsCommand()
    this.caseState
      .setModel(this.caseId, choice.model)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        error: (err) => console.error('[CaseChat] Failed to set the AI model', err),
      })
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

  protected closeAtAutocomplete(): void {
    this.autocomplete.closeAtSuggestions()
  }

  /**
   * Reset all state and reconnect SSE for a new caseId.
   * Called when the router reuses this component instance for a different case.
   */
  private reinitialise(): void {
    this.selectedTeamAgent.set(null)
    this.recipientChoice.set({ kind: 'auto' })
    this.sendError.set('')
    this.sendHint.set('')
    this.handRaises.set([])
    this.yieldingFloorAgent.set(null)
    // Cancel any pending terminal-close timer before reconnecting: a stale timer must
    // not close the freshly created EventSource for the reopened case.
    if (this.terminalCloseTimer !== null) {
      clearTimeout(this.terminalCloseTimer)
      this.terminalCloseTimer = null
    }
    this.eventSource?.close()
    this.eventSource = null
    this.dropCaseProbe()
    this.streamUnavailable.set(false)
    this.caseGone.set(false)
    this.events.set([])
    this.messageHtmlCache.clear()
    this.editingId.set(null)
    this.pendingRerun.set(null)
    this.rerunError.set(null)
    // The draft of the case on display: the one of the new case on a switch, the same one on a reopen.
    this.inputValue.set(this.drafts.load(this.caseId))
    this.isRunning.set(false)
    // isTerminal is now computed; clearing _sseStatus is sufficient.
    this._sseStatus.set('')
    this.confirmingDelete.set(false)
    this.rewindTarget.set(null)
    this.deleteMessageTarget.set(null)
    this.deleteFileTarget.set(null)
    this.streamingText.set('')
    this.collapsedTools.set(new Set())
    this.expandedToolGroups.set(new Set())
    this.isAtBottom.set(true)
    this.drawerPanel.set('files')
    this.fileOpenRequest.set(null)
    this.isEditing.set(false)
    this.autocomplete.reset()
    this.sideQuestions.dismiss()
    this.attachments.reset()
    this.referencedFiles.set([])
    this.annotations.set([])
    // A comment being written is about a message of the case left behind.
    this.annotator()?.close()
    this.voice.reset()
    this.connectSse()
  }

  /**
   * Re-entrancy guard for the async attachment path. canSend alone is not enough: it goes
   * false during the upload (isUploading), but that flag is cleared by the service before
   * postMessage sets isRunning, leaving a window where a second submit() could pass the
   * guard and post the same message twice. Set synchronously, cleared in a finally.
   */
  private submitting = false

  protected async submit(): Promise<void> {
    if (this.submitting) return
    const content = this.inputValue().trim()
    // A typed "/btw <question>" is a side question, never a message for the agent. It is the one thing the
    // composer accepts while the agent runs: it is answered aside, and posts nothing to the case.
    const sideQuestion = parseBtwCommand(content)
    if (sideQuestion !== undefined) {
      if (this.isGuest()) {
        // The backend refuses it too (403): a guest cannot make the model of the namespace answer.
        this.sendError.set('Side questions are not available to guests.')
        return
      }
      this.askSideQuestion(sideQuestion)
      return
    }
    // Anything else waits for the agent: the text stays in the composer.
    if (!this.canSend) return
    // Decided once: `/off` sends the rest of the text to the team only, without the command.
    const recipient = this.recipient()
    const off = recipient.kind === 'team' && recipient.reason === 'off'
    const body = off ? stripOffPrefix(content) : content
    // A typed "/effort <level>" is a command for the case, never a message for the agent. When the
    // effort cannot be changed here, the text stays in the composer.
    const effortCommand = this.teamChat() || off ? undefined : parseEffortCommand(content)
    if (effortCommand !== undefined) {
      if (effortCommand) {
        this.onEffortSelected(effortCommand)
      } else {
        // Missing or unknown level: show the levels instead of doing nothing.
        this.autocomplete.showEffortLevels()
      }
      return
    }
    // Same for "/model <name>": a command for the case, never a message for the agent. The name must be one of
    // the models the picker lists; anything else reopens the picker.
    const modelName = off ? undefined : parseModelCommand(content)
    if (modelName !== undefined) {
      const choice = modelName === null ? undefined : findModelChoice(this.modelChoiceList(), modelName)
      if (choice) {
        this.onModelSelected(choice)
      } else {
        this.autocomplete.showModelChoices()
      }
      return
    }
    // Referenced files are sent like uploaded ones (awaited, kept on a failed send), but have nothing to upload.
    const references = this.referencedFiles()
    // The comments on passages go with the message; only the ones sent leave the composer. One about a message that
    // the conversation no longer holds would be refused, and every send with it: it leaves, the user is told, and the
    // message waits to be sent again.
    const annotations = this.annotations()
    const stale = this.staleAnnotations(annotations)
    if (stale.length > 0) {
      this.removeAnnotations(stale)
      this.sendError.set(
        stale.length === 1
          ? 'A comment was about a message no longer in the conversation: it was removed. Send the message again.'
          : `${stale.length} comments were about messages no longer in the conversation: they were removed. ` +
              'Send the message again.'
      )
      return
    }
    if (this.attachments.hasAttachments() || references.length > 0) {
      this.submitting = true
      this.sending.set(true)
      try {
        const caseIdAtSubmit = this.caseId
        const mentions: string[] = []
        if (this.attachments.hasAttachments()) {
          const scope = resolveUploadScope(content, this.exchangeState.canWriteNamespace())
          const mention = await this.attachments.uploadAllAndBuildMention(scope)
          if (mention === null) return
          mentions.push(mention)
        }
        const referenceMention = buildReferenceMention(references)
        if (referenceMention) mentions.push(referenceMention)
        const mentionBlock = joinMentionLines(mentions)
        // An upload failure or a mid-flight case switch blocks the send: failed chips carry
        // the mapped errors (or the switch reset the batch), the input stays intact.
        if (this.caseId !== caseIdAtSubmit) return
        const sent = await this.postMessage(joinAttachmentMentions(body, mentionBlock), false, annotations, recipient)
        // Only a confirmed send clears the composer: on failure the text and the uploaded
        // chips stay, and a retry rebuilds the mention without re-uploading anything.
        if (sent && this.caseId === caseIdAtSubmit) {
          this.inputValue.set('')
          this.attachments.reset()
          this.referencedFiles.update((current) => withoutFileReferences(current, references))
          this.removeAnnotations(annotations)
        } else if (sent) {
          // The chat moved to another case meanwhile: its composer is not ours to touch, but the sent draft is gone.
          this.drafts.clear(caseIdAtSubmit)
        }
      } finally {
        this.submitting = false
        this.sending.set(false)
      }
      return
    }
    this.submitting = true
    this.sending.set(true)
    const caseIdAtSubmit = this.caseId
    try {
      const sent = await this.postMessage(body, false, annotations, recipient)
      if (sent && this.caseId === caseIdAtSubmit) this.removeAnnotations(annotations)
      if (sent && this.caseId === caseIdAtSubmit && this.inputValue().trim() === content) this.inputValue.set('')
      // The chat moved to another case meanwhile: its composer is not ours to touch, but the sent draft is gone.
      else if (sent && this.caseId !== caseIdAtSubmit) this.drafts.clear(caseIdAtSubmit)
    } finally {
      this.submitting = false
      this.sending.set(false)
    }
  }

  /**
   * Asks a side question: the answer shows in the aside, and neither the question nor the answer reaches the case.
   * Does nothing the case cannot take (ended, gone) or while an upload or a recording is under way, like a send;
   * an empty question keeps the text, to be completed.
   */
  private askSideQuestion(question: string): void {
    if (!question || this.composerClosed() || this.attachments.isUploading() || this.voice.isBusy()) return
    this.sideQuestions.ask(this.caseId, question)
    this.inputValue.set('')
    const input = this.composerInput()?.nativeElement
    if (input) {
      input.value = ''
      this.resizeComposer(input)
    }
  }

  /** The agent resumes from the history: its tool calls and its summary of the work so far. */
  protected continueAfterLimit(): void {
    // An attachment send in flight is not running yet: posting now would send two messages.
    if (
      this.isGuest() ||
      this.submitting ||
      this.attachments.isUploading() ||
      this.isRunning() ||
      this.composerClosed()
    )
      return
    void this.postMessage('Continue', true)
  }

  /**
   * The user asked an agent to act on a selection of an exchange document: send it right away when the
   * composer could send now, so the agent runs on it directly. Otherwise (a turn is running, the case is
   * over, an upload, a recording or a send is in flight) the message is put in the composer, never lost.
   * The files drawer stays open either way. In a room the message is still sent to an agent, routed by the
   * mention of the instruction, never by the chat composer.
   */
  protected onSelectionAction(action: ExchangeSelectionAction): void {
    const request = this.selectionRequests.register({
      ref: action.ref,
      from: action.from ?? 0,
      to: action.to ?? 0,
      selection: action.selection,
      ...(action.selectionMarkdown !== undefined ? { selectionMarkdown: action.selectionMarkdown } : {}),
      ...(action.selectionHtml !== undefined ? { selectionHtml: action.selectionHtml } : {}),
      instruction: action.instruction,
    })
    const message = buildSelectionMessage(action, request.id)
    if (
      !this.isRunning() &&
      !this.composerClosed() &&
      !this.attachments.isUploading() &&
      !this.submitting &&
      !this.voice.isBusy()
    ) {
      // A selection action asks an agent: in a room it must not go as a plain message to the people (#2114).
      // Routed by the server from its leading @mention, else the last selected agent, else the default one.
      this.postMessage(message, !this.isGuest())
      return
    }
    const draft = this.inputValue().trim()
    this.inputValue.set(draft ? `${draft}\n\n${message}` : message)
    queueMicrotask(() => this.composerInput()?.nativeElement.focus())
  }

  /**
   * Ties the answer of an agent to the selection request it belongs to, from the event stream: the USER message
   * that carries the request marker starts the wait, and the FIRST agent message after it settles the request (the
   * agent hand-offs and delegation details that follow are not looked at). An error, or a case that is killed,
   * fails it. A marker unknown to the service (replayed history after a page reload) is ignored.
   */
  private trackSelectionRequest(event: CaseEvent): void {
    if (event.type === 'MessageEvent') {
      const message = event as CaseMessageEvent
      const text = this.extractText(message)
      if (message.actor.role === 'USER') {
        const id = /\[selection-request:([\w-]+)\]/.exec(text)?.[1]
        if (id && this.selectionRequests.get(id)?.status === 'waiting') this.awaitedSelectionRequest = id
      } else if (message.actor.role === 'AGENT' && this.awaitedSelectionRequest) {
        const id = this.awaitedSelectionRequest
        this.awaitedSelectionRequest = null
        const { explanation, proposal } = parseProposal(text)
        if (proposal !== null) this.selectionRequests.propose(id, proposal, explanation)
        else this.selectionRequests.answer(id, text.trim())
      }
    } else if (event.type === 'ErrorEvent') {
      this.failSelectionRequests((event as ErrorEvent).message || 'The agent failed')
    } else if (event.type === 'CaseStatusEvent') {
      const status = (event as CaseStatusEvent).status as string
      if (status === 'KILLED' || status === 'ERROR')
        this.failSelectionRequests('The case ended before the agent answered')
    }
  }

  private failSelectionRequests(error: string): void {
    this.awaitedSelectionRequest = null
    this.selectionRequests.failWaiting(error)
  }

  private postMessage(
    content: string,
    resumeAgent = false,
    annotations: DraftAnnotation[] = [],
    recipient: ComposerRecipient = this.recipient()
  ): Promise<boolean> {
    this.sendError.set('')
    this.retryableError.set(null)
    this.sendHint.set('')
    // Continue, a solo case and a /prompt command keep the legacy request (no mode): the server expands the prompt and
    // selects the agent. A guest and a member who cannot address agents resolve to the team.
    const legacy = resumeAgent || recipient.kind === 'solo' || recipient.kind === 'command'
    const agentName = !legacy && recipient.kind === 'agent' ? recipient.agentName : null
    const humanOnly = !legacy && !agentName
    if (!humanOnly) {
      this.isRunning.set(true)
      this.streamingText.set('')
    }

    const post = (mode: 'AGENT' | 'HUMAN' | null): Promise<boolean> =>
      firstValueFrom(
        this.http.post(`${this.config.basePath}/api/cases/${this.caseId}/messages`, {
          content,
          userId: 'default-user',
          ...(annotations.length ? { annotations: toAnnotationRequests(annotations) } : {}),
          ...(mode === 'AGENT' && agentName
            ? { mode: AddMessageRequestModeEnum.AGENT, agentName }
            : mode === 'HUMAN'
              ? { mode: AddMessageRequestModeEnum.HUMAN }
              : {}),
        } satisfies AddMessageRequest & { userId: string })
      ).then(() => true)

    const caseIdAtSend = this.caseId
    const mode = legacy ? null : agentName ? 'AGENT' : 'HUMAN'
    return post(mode).catch(async (err) => {
      // A turn started meanwhile: the message is not lost, it goes to the team and the agent reads it next turn.
      if (mode === 'AGENT' && err instanceof HttpErrorResponse && err.status === 409) {
        // The chat moved to another case meanwhile: its state is not ours to touch.
        if (this.caseId !== caseIdAtSend) return false
        this.isRunning.set(this.isRunningPerLog())
        const sent = await post('HUMAN').catch((second: unknown) => {
          this.reportSendFailure(second, annotations)
          return false
        })
        if (sent) {
          this.sendHint.set(
            'An agent started working meanwhile: your message went to the team, it will read it on its next turn.'
          )
        }
        return sent
      }
      this.reportSendFailure(err, annotations)
      if (!humanOnly) this.isRunning.set(false)
      return false
    })
  }

  /** Tells the user the message was not sent, with the reason when the server gave one for a comment. */
  private reportSendFailure(err: unknown, annotations: DraftAnnotation[]): void {
    // A comment the server refuses would be refused again on every retry: say which rule it breaks.
    const reason =
      annotations.length > 0 && err instanceof HttpErrorResponse && err.status === 400
        ? (err.error as { message?: string } | null)?.message
        : undefined
    this.sendError.set(reason ? `The message was not sent: ${reason}` : 'The message was not sent. Please try again.')
    this.retryableError.set(this.sendError())
    console.error('[CaseChat] Failed to send message', err)
  }

  // ---------------------------------------------------------------------------
  // Edit and re-run of a user message
  // ---------------------------------------------------------------------------

  /**
   * Whether the pencil and the reload button are offered on a message: it is the current user's own message, the case is idle and
   * open, and no other bubble is being edited or re-run. The server holds the same rules (author, idle case);
   * these only decide what is offered.
   */
  protected canEditMessage(message: CaseMessageEvent): boolean {
    return (
      !this.isGuest() &&
      !this.isRunning() &&
      !this.composerClosed() &&
      this.activeEditId() === null &&
      this.pendingRerun() === null &&
      isAuthorOf(message.actor, this.currentUserId()) &&
      !this.isTeamMessage(message) &&
      !this.isHandoffMessage(message)
    )
  }

  /**
   * The text the editor starts from: what the user wrote in the text parts of the message, which a re-run replaces.
   * The lines of its files are not part of it: they are shown as chips, and put back by [rerunMessage].
   */
  protected editText(message: CaseMessageEvent): string {
    return splitAttachmentMentions(textOfMessage(message)).body
  }

  /** Whether the bubble of [message] is the editor right now. */
  protected isEditingMessage(message: CaseMessageEvent): boolean {
    return this.activeEditId() === message.id
  }

  /** Why the last re-run of [message] was refused, if it was. */
  protected rerunErrorOf(message: CaseMessageEvent): string | null {
    const error = this.rerunError()
    return error?.eventId === message.id ? error.message : null
  }

  protected startMessageEdit(message: CaseMessageEvent): void {
    if (!this.canEditMessage(message)) return
    this.rerunError.set(null)
    this.editingId.set(message.id)
  }

  protected cancelMessageEdit(): void {
    this.editingId.set(null)
  }

  /**
   * Runs again from the message [message] with its text as it is: exactly the Rerun of the editor opened and sent
   * without a change, through [rerunMessage] (same request, same pending display, same restoration on a refusal).
   * Offered under the same conditions as the pencil, which are checked again here.
   */
  protected reloadMessage(message: CaseMessageEvent): Promise<void> {
    if (!this.canEditMessage(message)) return Promise.resolve()
    return this.rerunMessage(message, this.editText(message))
  }

  /**
   * Runs again from the message [message], with [text] in its place, [text] being what the user wrote: the lines of
   * the files the message carries are put back after it, as they were sent. The bubble shows the new text at once
   * and what followed it disappears, without anything being removed from the log: the server's re-run message
   * confirms it through the stream. A refusal puts the display back and says why.
   */
  protected async rerunMessage(message: CaseMessageEvent, text: string): Promise<void> {
    const { mentions } = splitAttachmentMentions(textOfMessage(message))
    // A message of files only has nothing to say: it is still a message to run again. So is a message of comments
    // only, whose comments the server keeps.
    const content = joinAttachmentMentions(text.trim(), mentions)
    const hasContent = !!content || annotationsOf(message).length > 0
    if (!hasContent || this.isRunning() || this.composerClosed() || this.pendingRerun() !== null) return
    const caseIdAtSend = this.caseId
    this.rerunError.set(null)
    this.editingId.set(null)
    this.pendingRerun.set({ targetId: message.id, text: content })
    this.isRunning.set(true)
    try {
      await firstValueFrom(
        this.http.post(`${this.config.basePath}/api/cases/${caseIdAtSend}/messages`, {
          content,
          rerunOf: message.id,
        })
      )
    } catch (err) {
      console.error('[CaseChat] Failed to re-run a message', err)
      // The chat moved to another case meanwhile: its state was reset, and is not ours to touch.
      if (this.caseId !== caseIdAtSend) return
      this.pendingRerun.set(null)
      // Not simply idle: another run may have started on the case, which is what a 409 can mean.
      this.isRunning.set(this.isRunningPerLog())
      this.rerunError.set({
        eventId: message.id,
        message: rerunErrorMessage(err instanceof HttpErrorResponse ? err.status : undefined),
      })
    }
  }

  /** Whether the log says that the case runs, which is where the running state comes back to after a refusal. */
  private isRunningPerLog(): boolean {
    const latest = this.events().findLast((event) => runningAfter(event) !== null)
    return !!latest && runningAfter(latest) === true
  }

  protected interrupt(): void {
    this.http.post(`${this.config.basePath}/api/cases/${this.caseId}/interrupt`, {}).subscribe({
      // Server transitions to IDLE; SSE stays open. We'll update isRunning on CaseStatusEvent.
      error: (err) => console.error('[CaseChat] Failed to interrupt case', err),
    })
  }

  protected kill(): void {
    this.http.post(`${this.config.basePath}/api/cases/${this.caseId}/kill`, {}).subscribe({
      // Server transitions to KILLED; SSE handler will close the EventSource on CaseStatusEvent.
      error: (err) => console.error('[CaseChat] Failed to kill case', err),
    })
    this.confirmingKill.set(false)
  }

  protected reopen(): void {
    this.http.post(`${this.config.basePath}/api/cases/${this.caseId}/reopen`, {}).subscribe({
      next: () => {
        this.caseState.updateCaseStatus(this.caseId, 'IDLE')
        this.reinitialise()
      },
      error: (err) => console.error('[CaseChat] Failed to reopen case', err),
    })
  }

  /**
   * Rewinding rewrites the history, so it is offered only when nothing else is moving on the case: the agent
   * is idle, the case is open (a terminal case is reopened first), nothing is being posted, and the user
   * can write to it. Never in a shared case: it would erase or fork history that the others have read or answered.
   */
  protected canRewind(): boolean {
    return (
      !this.teamChat() &&
      !this.isGuest() &&
      this.canAttach() &&
      !this.isRunning() &&
      !this.composerClosed() &&
      !this.attachments.isUploading() &&
      !this.voice.isBusy() &&
      !this.submitting &&
      !this.rewinding
    )
  }

  /**
   * Whether the rewind button is offered under [message], in its actions bar: a user message of the current user, never
   * an agent message nor a teammate's (a teammate's turn carries no buttons), while the case can be rewound (see
   * [canRewind]).
   */
  protected canRewindMessage(message: CaseMessageEvent): boolean {
    return (
      message.actor.role === 'USER' &&
      !this.isTeammate(message.actor) &&
      !this.isTeamMessage(message) &&
      !this.isHandoffMessage(message) &&
      this.canRewind()
    )
  }

  /** Opens the confirmation for a user message; rewinding is destructive, so it never acts directly. */
  protected askRewind(event: CaseMessageEvent): void {
    if (!this.canRewindMessage(event)) return
    this.rewindTarget.set(event)
  }

  /**
   * Removes the confirmed message and everything after it, then puts its text back in the composer.
   * The server answers with the case back to IDLE; the history is then replayed from a fresh stream, which
   * no longer carries the removed events. Nothing is sent: the user edits the text and posts it again.
   */
  protected rewind(): void {
    const target = this.rewindTarget()
    this.rewindTarget.set(null)
    if (!target || !this.canRewind()) return
    const caseIdAtRewind = this.caseId
    const text = this.extractText(target)
    // What stays of the conversation: the comments waiting on it are kept, and the ones the rewound message carried
    // come back in the composer with its text.
    const conversation = this.conversationEvents()
    const kept = new Set(
      conversation
        .slice(
          0,
          Math.max(
            0,
            conversation.findIndex((event) => event.id === target.id)
          )
        )
        .map((e) => e.id)
    )
    // Never more than a message carries: the waiting ones first, then those of the rewound message.
    const annotations = [
      ...this.annotations().filter((annotation) => kept.has(annotation.eventId)),
      ...annotationsOf(target)
        .filter((annotation) => kept.has(annotation.eventId))
        .map(({ eventId, quote, comment }) => this.newDraft({ eventId, quote, comment, from: -1, to: -1 })),
    ].slice(0, MAX_ANNOTATIONS_PER_MESSAGE)
    this.rewinding = true
    this.http
      .post(`${this.config.basePath}/api/cases/${caseIdAtRewind}/rewind`, { eventId: target.id })
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: () => {
          this.rewinding = false
          // The user moved to another case meanwhile: its composer is not ours to fill.
          if (this.caseId !== caseIdAtRewind) return
          this.caseState.updateCaseStatus(caseIdAtRewind, 'IDLE')
          this.reinitialise()
          this.inputValue.set(text)
          this.annotations.set(annotations)
          afterNextRender(() => this.composerInput()?.nativeElement.focus(), { injector: this.injector })
        },
        error: (err) => {
          this.rewinding = false
          console.error('[CaseChat] Failed to rewind case', err)
        },
      })
  }

  /**
   * Whether the delete button is offered under [message]: an agent message (also in a shared case, where it may be the
   * answer to a message that was just deleted), or a message of the current user. Never a teammate's message, nor the
   * marker that gave an agent the floor. The server holds the same rules (author, idle case, Case WRITE); these only
   * decide what is offered. Like Rewind, only while nothing else is moving on the case.
   */
  protected canDeleteMessage(message: CaseMessageEvent): boolean {
    return (
      !this.isGuest() &&
      this.canAttach() &&
      !this.isRunning() &&
      !this.composerClosed() &&
      !this.submitting &&
      !this.deletingMessage &&
      this.activeEditId() === null &&
      this.pendingRerun() === null &&
      !this.isHandoffMessage(message) &&
      (message.actor.role === 'AGENT' || isAuthorOf(message.actor, this.currentUserId()))
    )
  }

  /** Opens the confirmation for a message; a deletion cannot be undone, so it never acts directly. */
  protected askDeleteMessage(message: CaseMessageEvent): void {
    if (!this.canDeleteMessage(message)) return
    this.deleteMessageTarget.set(message)
  }

  /**
   * Deletes the confirmed message for good. It leaves the timeline at once; the event of the stream that follows tells
   * every client, this one included, which events went (removing them again is harmless). On a refusal the message
   * stays and the reason is shown.
   */
  protected deleteMessage(): void {
    const target = this.deleteMessageTarget()
    this.deleteMessageTarget.set(null)
    if (!target || !this.canDeleteMessage(target)) return
    const caseIdAtDelete = this.caseId
    this.sendError.set('')
    this.deletingMessage = true
    this.http
      .delete(`${this.config.basePath}/api/cases/${caseIdAtDelete}/messages/${target.id}`)
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: () => {
          this.deletingMessage = false
          if (this.caseId === caseIdAtDelete) this.removeEvents([target.id])
        },
        error: (err: unknown) => {
          this.deletingMessage = false
          console.error('[CaseChat] Failed to delete a message', err)
          // The chat moved to another case meanwhile: its state was reset, and is not ours to touch.
          if (this.caseId !== caseIdAtDelete) return
          this.sendError.set(deleteMessageErrorMessage(err instanceof HttpErrorResponse ? err.status : undefined))
        },
      })
  }

  /**
   * Takes events out of the timeline for good: they were deleted. Everything the chat holds about them goes too (their
   * rendered markdown, the editor or the error open on one of them, the comments written about them).
   */
  private removeEvents(ids: readonly string[]): void {
    if (ids.length === 0) return
    const removed = new Set(ids)
    this.events.update((previous) => previous.filter((event) => !removed.has(event.id)))
    for (const id of ids) this.messageHtmlCache.delete(id)
    const editing = this.editingId()
    if (editing !== null && removed.has(editing)) this.editingId.set(null)
    const failure = this.rerunError()
    if (failure && removed.has(failure.eventId)) this.rerunError.set(null)
    const pending = this.pendingRerun()
    if (pending && removed.has(pending.targetId)) this.pendingRerun.set(null)
    const comments = this.annotations()
    const kept = comments.filter((annotation) => !removed.has(annotation.eventId))
    if (kept.length !== comments.length) this.annotations.set(kept)
  }

  /**
   * Whether the delete button is offered on a file a message carries: the user can write the exchange the file is in
   * (the case, or the namespace). Deleting it removes the file from the exchange, not the message that mentions it.
   */
  protected canDeleteFile(file: MentionedFile): boolean {
    return (
      !this.isGuest() &&
      !this.composerClosed() &&
      (file.scope === ExchangeFileEntryScopeEnum.CASE
        ? this.exchangeState.canWriteCase()
        : file.scope === ExchangeFileEntryScopeEnum.NAMESPACE
          ? this.exchangeState.canWriteNamespace()
          : this.exchangeState.canWriteIn(file.scope))
    )
  }

  /** Opens the confirmation for a file; the deletion cannot be undone, so it never acts directly. */
  protected askDeleteFile(file: MentionedFile): void {
    if (!this.canDeleteFile(file)) return
    this.deleteFileTarget.set(file)
  }

  /** Deletes the confirmed file from its exchange. The message that carries it is left as it is. */
  protected async deleteFile(): Promise<void> {
    const target = this.deleteFileTarget()
    this.deleteFileTarget.set(null)
    if (!target || !this.canDeleteFile(target)) return
    const caseIdAtDelete = this.caseId
    this.sendError.set('')
    const result = await this.exchangeState.deleteFile(target.scope, target.path)
    if (!result.success && this.caseId === caseIdAtDelete) {
      this.sendError.set(result.error ?? 'The file could not be deleted.')
    }
  }

  protected extractText(event: CaseMessageEvent): string {
    // Only parts that carry text: the Audio part of a voice message has none, its transcript is the Text part.
    return (
      event.content
        ?.filter((c): c is import('@whoz-oss/agentos-api-client').Text => 'content' in c)
        .map((c) => c.content)
        .join('') ?? ''
    )
  }

  protected formatToolArguments(args: string | null): string | null {
    return args === null ? null : this.formatStructuredData(args)
  }

  protected formatToolDuration(call: ToolCall): string | null {
    const durationMs = call.response?.durationMs
    if (typeof durationMs !== 'number' || !Number.isFinite(durationMs)) return null
    return durationMs < 1000 ? `${durationMs} ms` : `${(durationMs / 1000).toFixed(durationMs < 10_000 ? 1 : 0)} s`
  }

  protected formatToolMetadata(call: ToolCall): string | null {
    const metadata = call.response?.toolMetadata
    if (!metadata || typeof metadata !== 'object' || Array.isArray(metadata) || Object.keys(metadata).length === 0) {
      return null
    }
    return this.formatStructuredData(metadata)
  }

  protected isToolMetadataStructured(call: ToolCall): boolean {
    return this.isStructuredPayload(call.response?.toolMetadata)
  }

  protected extractToolOutput(call: ToolCall): string | null {
    const output = this.extractToolOutputValue(call)
    return output === null || output === undefined ? null : this.formatStructuredData(output)
  }

  protected isToolOutputStructured(call: ToolCall): boolean {
    return this.isStructuredPayload(this.extractToolOutputValue(call))
  }

  private extractToolOutputValue(call: ToolCall): unknown {
    if (!call.response) return null
    const output = call.response.output as unknown
    if (output === null || output === undefined) return null

    // Most tools currently use { content }, but retain the complete payload when a tool
    // returns another shape or a malformed value.
    if (typeof output === 'object' && 'content' in output) {
      const content = (output as { content?: unknown }).content
      if (content !== undefined && content !== null) return content
    }
    return output
  }

  /** True when a payload can be displayed as formatted JSON rather than plain text. */
  protected isStructuredPayload(value: unknown): boolean {
    if (typeof value !== 'string') return value !== null && value !== undefined
    try {
      JSON.parse(value)
      return true
    } catch {
      return false
    }
  }

  /**
   * Recursively unescape string values in a parsed JSON structure.
   * Handles backends that double-encode newlines (\\n → \n) inside JSON string values.
   */
  private unescapeStringValues(value: unknown): unknown {
    if (typeof value === 'string') {
      // Replace literal \n, \t, \r sequences with real whitespace characters
      return value.replace(/\\n/g, '\n').replace(/\\t/g, '\t').replace(/\\r/g, '\r')
    }
    if (Array.isArray(value)) {
      return value.map((item) => this.unescapeStringValues(item))
    }
    if (value !== null && typeof value === 'object') {
      return Object.fromEntries(
        Object.entries(value as Record<string, unknown>).map(([k, v]) => [k, this.unescapeStringValues(v)])
      )
    }
    return value
  }

  /** Pretty-print valid structured payloads without hiding malformed or plain-text values. */
  protected formatStructuredData(value: unknown): string {
    if (typeof value === 'string') {
      try {
        const parsed = this.unescapeStringValues(JSON.parse(value))
        return JSON.stringify(parsed, null, 2)
      } catch {
        // Not valid JSON — unescape literal \n sequences so plain-text args render with line breaks
        return value.replace(/\\n/g, '\n').replace(/\\t/g, '\t').replace(/\\r/g, '\r')
      }
    }
    try {
      const formatted = JSON.stringify(this.unescapeStringValues(value), null, 2)
      return formatted ?? String(value)
    } catch {
      return String(value)
    }
  }

  /** Local time for message cards; the full source timestamp remains available via title. */
  protected formatMessageTime(timestamp: string): string {
    const date = new Date(timestamp)
    if (Number.isNaN(date.getTime())) return ''
    return new Intl.DateTimeFormat(undefined, { hour: '2-digit', minute: '2-digit', hour12: false }).format(date)
  }

  protected formatMessageTimestampTitle(timestamp: string): string {
    const date = new Date(timestamp)
    return Number.isNaN(date.getTime()) ? timestamp : date.toLocaleString()
  }

  /** Local date and time for technical log lines, which can be days apart; the full timestamp stays in the title. */
  protected formatMessageDateTime(timestamp: string): string {
    const date = new Date(timestamp)
    if (Number.isNaN(date.getTime())) return ''
    return new Intl.DateTimeFormat(undefined, {
      year: 'numeric',
      month: '2-digit',
      day: '2-digit',
      hour: '2-digit',
      minute: '2-digit',
      second: '2-digit',
      hour12: false,
    }).format(date)
  }

  protected toggleToolCall(requestId: string): void {
    this.collapsedTools.update((set) => {
      const next = new Set(set)
      if (next.has(requestId)) {
        next.delete(requestId)
      } else {
        next.add(requestId)
      }
      return next
    })
  }

  /** Collapsed by default: a tool call is expanded only when its id is in the set */
  protected isToolCallExpanded(requestId: string): boolean {
    return this.collapsedTools().has(requestId)
  }

  protected toggleToolGroup(groupId: string): void {
    this.expandedToolGroups.update((set) => {
      const next = new Set(set)
      if (next.has(groupId)) {
        next.delete(groupId)
      } else {
        next.add(groupId)
      }
      return next
    })
  }

  /** Collapsed by default: a group is expanded only when its id is in the set. */
  protected isToolGroupExpanded(groupId: string): boolean {
    return this.expandedToolGroups().has(groupId)
  }

  /** Human sentence for a tool call ("Reading foo.ts"), shown instead of the raw tool name. */
  protected toolCallLabel(call: ToolCall): string {
    return toolActivityLabel(call.toolName, call.args)
  }

  protected toolGroupSummary(calls: ToolCall[]): ToolGroupSummary {
    return summarizeToolGroup(calls)
  }

  /**
   * What a message shows as its text, which is also what is copied: the text of a user message without the lines of
   * the files it carries (shown as chips), the whole text otherwise.
   */
  private bodyOf(message: CaseMessageEvent): string {
    const text = this.extractText(message)
    return message.actor.role === 'USER' ? splitAttachmentMentions(text).body : text
  }

  /** Extract plain text from a message item for clipboard copy: what the bubble shows, without the file lines. */
  protected messageText(item: TimelineItem & { kind: 'message' }): string {
    return this.bodyOf(item.event)
  }

  /** How long the turn took, in the shortest form that still carries the information. */
  protected turnDuration(metrics: TurnMetrics): string | null {
    return metrics.durationMs === undefined ? null : formatTurnDuration(metrics.durationMs)
  }

  /**
   * The exact token count, for the cell that shows it rounded.
   *
   * Only the count: the provider and model are already on screen for the turn, beside the agent's
   * name ([agentModelAttribution]), so repeating them in a tooltip that only a mouse can reach
   * hides nothing and says it twice.
   */
  protected turnTokensTitle(metrics: TurnMetrics): string {
    return `${metrics.totalTokens.toLocaleString()} tokens`
  }

  /** Durable provider/model/effort attribution carried by the agent MessageEvent itself. */
  protected agentModelAttribution(message: CaseMessageEvent): string | null {
    if (message.actor.role !== 'AGENT') return null
    const effort = messageEffortLabel(message.reasoningEffort, message.requestedReasoningEffort)
    const parts = [message.llmProvider, message.llmModel, effort].filter((part): part is string => !!part)
    return parts.length ? parts.join(' · ') : null
  }

  // ---------------------------------------------------------------------------
  // Markdown rendering
  // ---------------------------------------------------------------------------

  /**
   * Render markdown to sanitized SafeHtml synchronously.
   * Called once per MessageEvent at SSE ingestion time.
   */
  private renderMarkdown(text: string): SafeHtml {
    return this.markdown.render(text)
  }

  // ---------------------------------------------------------------------------
  // Technical event mapping
  // ---------------------------------------------------------------------------

  /**
   * Events with a dedicated chat rendering or side effect must not also become fallback log
   * rows. Keep orchestration events out of this list: they remain useful technical history.
   */
  private isEventConsumedElsewhere(event: CaseEvent): boolean {
    switch (event.type) {
      case 'MessageEvent':
      case 'ToolRequestEvent':
      case 'ToolResponseEvent':
      case 'QuestionEvent':
      case 'AnswerEvent':
      case 'CaseUpdatedEvent':
      case 'TextChunkEvent':
        return true
      case 'ThinkingEvent':
        // Transient progress signal, already shown by the agent-activity line and never persisted: rendering it
        // would make the live timeline differ from the replayed one and split the tool groups.
        return true
      default:
        return false
    }
  }

  private toIterationLimitNotice(event: AgentFinishedEvent): ExecutionNotice {
    return {
      severity: 'warning',
      title: 'Iteration limit reached',
      detail:
        `${event.agentName} stopped after ${event.maxIterationsReached} iterations, before finishing. ` +
        'Its last message sums up the progress.',
    }
  }

  private toWarningNotice(event: WarnEvent): ExecutionNotice {
    return { severity: 'warning', title: 'Warning', detail: event.message }
  }

  /**
   * Map a CaseEvent to an ExecutionNotice for display in the timeline. WarnEvent has its own
   * notice, shown outside technical mode (see toWarningNotice).
   *
   * ErrorEvent is an immutable historical fact and always produces a notice.
   * CaseStatusEvent notices are assertions about the PRESENT state: only the LATEST
   * CaseStatusEvent (identified by lastCaseStatusEventId) may emit a terminal banner.
   * A superseded KILLED/ERROR falls through to the generic technical log item instead,
   * preserving history without claiming a false current state.
   */
  private toExecutionNotice(event: CaseEvent, lastCaseStatusEventId: string | null = null): ExecutionNotice | null {
    switch (event.type) {
      case 'ErrorEvent':
        return { severity: 'error', title: 'Execution error', detail: (event as ErrorEvent).message }
      case 'CaseStatusEvent': {
        // Only the latest CaseStatusEvent may render a terminal notice.
        if (event.id !== lastCaseStatusEventId) return null
        const status = (event as CaseStatusEvent).status
        if (status === 'ERROR') return { severity: 'terminal', title: 'Execution ended with an error' }
        if (status === 'KILLED') return { severity: 'terminal', title: 'Execution was killed' }
        return null
      }
      default:
        return null
    }
  }

  private toTechnicalItem(event: CaseEvent): TechnicalItem {
    return { ...this.describeTechnicalEvent(event), timestamp: event.timestamp }
  }

  private describeTechnicalEvent(event: CaseEvent): Pick<TechnicalItem, 'label' | 'detail'> {
    switch (event.type) {
      case 'CaseStatusEvent':
        return { label: `Status: ${(event as CaseStatusEvent).status}` }
      case 'AgentRunningEvent':
        return { label: `Agent running: ${(event as AgentRunningEvent).agentName}` }
      case 'AgentFinishedEvent':
        return { label: `Agent finished: ${(event as AgentFinishedEvent).agentName}` }
      case 'AgentSelectedEvent':
        return { label: `Agent selected: ${(event as AgentSelectedEvent).agentName}` }
      case 'IntentionGeneratedEvent': {
        const e = event as IntentionGeneratedEvent
        return { label: `Intention → ${e.toolName}`, detail: e.intention }
      }
      case 'ToolSelectedEvent':
        return { label: `Tool selected: ${(event as ToolSelectedEvent).toolName}` }
      default:
        // Defensive fallback for known but not specifically formatted events, and for
        // forward-compatible payloads received at runtime.
        return {
          label: `Event: ${(event as { type?: string }).type ?? 'unknown'}`,
          detail: this.formatStructuredData(event),
        }
    }
  }
}
