import { Injectable, computed, inject, signal } from '@angular/core'
import { DurableApiService, errorMessage } from '../../core/durable-api.service'
import { SupervisorFeed } from '../../core/models'

const REFRESH_MS = 15_000
const WIDTH_STORAGE_KEY = 'durable.supervisorDrawer.width'
const PROMPT_HEIGHT_STORAGE_KEY = 'durable.supervisorDrawer.promptHeight'
export const DEFAULT_DRAWER_WIDTH = 420
export const MIN_DRAWER_WIDTH = 300
export const MAX_DRAWER_WIDTH = 900
export const DEFAULT_PROMPT_HEIGHT = 84
export const MIN_PROMPT_HEIGHT = 56
export const MAX_PROMPT_HEIGHT = 360

function clampWidth(width: number): number {
  const maxViewport =
    typeof window !== 'undefined' ? Math.max(MIN_DRAWER_WIDTH, Math.floor(window.innerWidth * 0.75)) : MAX_DRAWER_WIDTH
  return Math.min(Math.min(MAX_DRAWER_WIDTH, maxViewport), Math.max(MIN_DRAWER_WIDTH, Math.round(width)))
}

function clampPromptHeight(height: number): number {
  const maxViewport =
    typeof window !== 'undefined' ? Math.max(MIN_PROMPT_HEIGHT, Math.floor(window.innerHeight * 0.5)) : MAX_PROMPT_HEIGHT
  return Math.min(Math.min(MAX_PROMPT_HEIGHT, maxViewport), Math.max(MIN_PROMPT_HEIGHT, Math.round(height)))
}

function loadInitialWidth(): number {
  try {
    const raw = typeof localStorage !== 'undefined' ? Number(localStorage.getItem(WIDTH_STORAGE_KEY)) : NaN
    return Number.isFinite(raw) && raw >= MIN_DRAWER_WIDTH ? clampWidth(raw) : DEFAULT_DRAWER_WIDTH
  } catch {
    return DEFAULT_DRAWER_WIDTH
  }
}

function loadInitialPromptHeight(): number {
  try {
    const raw = typeof localStorage !== 'undefined' ? Number(localStorage.getItem(PROMPT_HEIGHT_STORAGE_KEY)) : NaN
    return Number.isFinite(raw) && raw >= MIN_PROMPT_HEIGHT ? clampPromptHeight(raw) : DEFAULT_PROMPT_HEIGHT
  } catch {
    return DEFAULT_PROMPT_HEIGHT
  }
}

/**
 * State of the Agent drawer: open or not, the watch it follows, the feed of the supervisor and what is being sent. Lives at the root because the
 * topbar button (and its badge of open questions) exists whether the drawer is open or not. The feed is polled only while the page is visible.
 */
@Injectable({ providedIn: 'root' })
export class SupervisorDrawerService {
  private readonly api = inject(DurableApiService)
  private timer: ReturnType<typeof setInterval> | undefined

  readonly open = signal(false)
  /** Width of the right-hand drawer in pixels, resizable by dragging its left border and persisted in localStorage. */
  readonly width = signal<number>(loadInitialWidth())
  /** Height of the prompt textarea in pixels, resizable by dragging its top splitter and persisted in localStorage. */
  readonly promptHeight = signal<number>(loadInitialPromptHeight())
  /** The watch whose page is shown (the drawer then follows its supervisor case); null = every watch in mode Fix. */
  readonly watchId = signal<string | null>(null)
  readonly feed = signal<SupervisorFeed | null>(null)
  readonly error = signal<string | null>(null)
  readonly sending = signal(false)
  readonly answering = signal<string | null>(null)
  readonly configChangeBusy = signal<string | null>(null)

  readonly questions = computed(() => this.feed()?.questions ?? [])
  readonly casePrompts = computed(() => this.feed()?.casePrompts ?? [])
  readonly openQuestions = computed(() => this.questions().length + this.casePrompts().length)
  readonly busy = computed(() => this.sending() || this.feed()?.busy === true)
  readonly modelName = computed(() => this.feed()?.modelName ?? 'BIGGEST_SUPERVISOR')
  readonly availableModels = computed(() => this.feed()?.availableModels ?? ['BIGGEST_SUPERVISOR', 'BIG_SUPERVISOR', 'SMALL_SUPERVISOR'])

  private fastPollTimer: ReturnType<typeof setInterval> | undefined

  /** Starts the refresh; called once by the shell. */
  start(): void {
    if (this.timer) return
    this.refresh()
    this.timer = setInterval(() => {
      if (document.visibilityState === 'visible') this.refresh()
    }, REFRESH_MS)
  }

  stop(): void {
    if (this.timer) clearInterval(this.timer)
    this.timer = undefined
    this.stopFastPoll()
  }

  toggle(): void {
    this.open.update((v) => !v)
    if (this.open()) this.refresh()
  }

  setWidth(px: number): void {
    const next = clampWidth(px)
    this.width.set(next)
    try {
      if (typeof localStorage !== 'undefined') localStorage.setItem(WIDTH_STORAGE_KEY, String(next))
    } catch {
      // Ignore storage quota or privacy errors
    }
  }

  setPromptHeight(px: number): void {
    const next = clampPromptHeight(px)
    this.promptHeight.set(next)
    try {
      if (typeof localStorage !== 'undefined') localStorage.setItem(PROMPT_HEIGHT_STORAGE_KEY, String(next))
    } catch {
      // Ignore storage quota or privacy errors
    }
  }

  followWatch(id: string | null): void {
    if (this.watchId() === id) return
    this.watchId.set(id)
    this.refresh()
  }

  refresh(): void {
    this.api.supervisor(this.watchId() ?? undefined).subscribe({
      next: (feed) => {
        this.feed.set(feed)
        this.error.set(null)
        if (feed.busy) {
          this.startFastPoll()
        } else {
          this.stopFastPoll()
        }
      },
      // A service that predates the supervisor: the drawer just has nothing to show.
      error: (e) => {
        this.error.set(errorMessage(e))
        this.stopFastPoll()
      },
    })
  }

  answer(incidentId: string, choice: string): void {
    this.answering.set(incidentId)
    this.api.answerSupervisorQuestion(incidentId, choice).subscribe({
      next: () => {
        this.answering.set(null)
        this.refresh()
      },
      error: (e) => {
        this.answering.set(null)
        this.error.set(errorMessage(e))
      },
    })
  }

  applyConfigChange(
    questionId: string,
    expectedPlanHash: string,
    secrets: Record<string, string>,
    done: () => void
  ): void {
    if (this.configChangeBusy()) return
    this.configChangeBusy.set(questionId)
    this.api.applySupervisorConfigChange(questionId, expectedPlanHash, secrets, this.watchId() ?? undefined).subscribe({
      next: () => {
        this.configChangeBusy.set(null)
        this.error.set(null)
        done()
        this.refresh()
        this.startFastPoll()
      },
      error: (e) => {
        this.configChangeBusy.set(null)
        this.error.set(errorMessage(e))
        this.refresh()
      },
    })
  }

  rejectConfigChange(questionId: string, comment: string | undefined, done: () => void): void {
    if (this.configChangeBusy()) return
    this.configChangeBusy.set(questionId)
    this.api.rejectSupervisorConfigChange(questionId, comment, this.watchId() ?? undefined).subscribe({
      next: () => {
        this.configChangeBusy.set(null)
        this.error.set(null)
        done()
        this.refresh()
        this.startFastPoll()
      },
      error: (e) => {
        this.configChangeBusy.set(null)
        this.error.set(errorMessage(e))
        this.refresh()
      },
    })
  }

  changeModel(modelName: string): void {
    const clean = modelName.trim()
    if (!clean) return
    this.api.updateSupervisorModel(clean, this.watchId() ?? undefined).subscribe({
      next: () => this.refresh(),
      error: (e) => this.error.set(errorMessage(e)),
    })
  }

  send(
    content: string,
    whenBusy: 'follow-up' | 'interrupt',
    done: () => void,
    answerToEventId?: string
  ): void {
    const text = content.trim()
    if (!text || this.sending()) return
    this.sending.set(true)
    this.api.sendSupervisorMessage(text, this.watchId() ?? undefined, whenBusy, answerToEventId).subscribe({
      next: (res) => {
        this.sending.set(false)
        this.error.set(null)
        done()
        this.refresh()
        if (res.posted) {
          this.startFastPoll()
        }
      },
      error: (e) => {
        this.sending.set(false)
        this.error.set(errorMessage(e))
      },
    })
  }

  private startFastPoll(): void {
    if (this.fastPollTimer) return
    this.fastPollTimer = setInterval(() => {
      if (document.visibilityState === 'visible') this.refresh()
    }, 1200)
  }

  private stopFastPoll(): void {
    if (this.fastPollTimer) clearInterval(this.fastPollTimer)
    this.fastPollTimer = undefined
  }
}

