import { SafeHtml } from '@angular/platform-browser'
import {
  Annotation,
  AnswerEvent,
  EnrichmentPhaseTrace,
  MessageEvent as CaseMessageEvent,
  QuestionEvent,
  ToolResponseEvent,
} from '@whoz-oss/agentos-api-client'
import { DelegationPresentation } from '../delegation/models/delegation.models'
import { TurnMetrics } from './turn-metrics'
import { MentionedFile } from '../composer-attachments/composer-attachments.utils'
import { ExchangeFileRef } from '../../services/exchange-state.service'
import { HandRaiseContext } from '../../services/case-agent-room.models'

export interface ToolCall {
  requestId: string
  toolName: string
  args: string | null
  /** ISO timestamp from the ToolRequestEvent. */
  timestamp?: string
  /** undefined = pending, defined = done */
  response?: ToolResponseEvent
  /** Enrichment phase traces from multi-step parameter generation (null when no enrichment). */
  enrichmentPhases?: EnrichmentPhaseTrace[] | null
  /** Exchange files this call wrote, for the Open actions; computed once per timeline build. */
  writtenFiles?: ExchangeFileRef[]
}

/** A technical event, displayed only when the technical logs preference is enabled. */
export interface TechnicalItem {
  label: string
  detail?: string
  /** ISO timestamp of the source event. */
  timestamp?: string
}

export interface ExecutionNotice {
  severity: 'warning' | 'error' | 'terminal'
  title: string
  detail?: string
}

export type TimelineItem =
  | {
      kind: 'message'
      event: CaseMessageEvent
      html: SafeHtml
      /**
       * The files the message carries, read from the lines the composer put at the end of its text (the text shown
       * in [html] is what comes before them). Only a user message has any.
       */
      files: MentionedFile[]
      /** The comments on passages of earlier messages that the message carries. Only a user message has any. */
      annotations: Annotation[]
      isFirstInGroup: boolean
      isLastInGroup: boolean
      /**
       * True while the message is being re-run: it shows the text that was sent, and what followed the
       * message it replaces is already hidden, until the server's own re-run message comes back.
       */
      pending: boolean
      /**
       * True while the agent run this message belongs to is not over (no `AgentFinishedEvent` after it yet). Only an
       * agent answer is ever marked: the layout where the answer is one block hides those, the streaming block shows them.
       */
      runOpen?: boolean
      /**
       * True for the answer the grouped layout made of several: it stands for messages that cannot be deleted one by
       * one from here, so it offers no delete.
       */
      folded?: boolean
      /**
       * What the agent turn this message closes cost, when the turn reported any usage.
       *
       * Set on the last agent message before the turn's `AgentFinishedEvent`, which is where the
       * reader looks for it: the answer is on screen, the question "what did that cost" is about
       * that answer.
       */
      metrics?: TurnMetrics
    }
  | { kind: 'tool'; call: ToolCall }
  /** A run of consecutive tool calls, collapsed into one card (see `groupToolCalls`). */
  | { kind: 'toolGroup'; groupId: string; calls: ToolCall[] }
  | { kind: 'streaming' }
  | { kind: 'notice'; notice: ExecutionNotice; eventId: string }
  | { kind: 'technical'; item: TechnicalItem; eventId: string }
  | { kind: 'question'; event: QuestionEvent; answer?: AnswerEvent }
  | { kind: 'delegation'; delegation: DelegationPresentation }
  /**
   * The message that gave an agent the floor after it raised its hand: shown as a compact marker of the room (who gave
   * the floor, to whom, for what), not as the user bubble the server wrote it as.
   */
  | { kind: 'handoff'; eventId: string; event: CaseMessageEvent; handRaise: HandRaiseContext }
