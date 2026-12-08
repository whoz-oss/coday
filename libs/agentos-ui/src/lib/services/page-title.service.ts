import { DOCUMENT } from '@angular/common'
import { computed, DestroyRef, effect, inject, Injectable, Injector, signal, untracked } from '@angular/core'
import { Title } from '@angular/platform-browser'
import { NavigationEnd, Router } from '@angular/router'
import { CaseStatusEnum } from '@whoz-oss/agentos-api-client'
import { filter } from 'rxjs'
import { CaseStateService } from './case-state.service'
import { CaseTitleStateService } from './case-title-state.service'
import { composePageTitle, PageContext, pageContextOf } from './page-title.utils'
import { ShellContextService } from './shell-context.service'

const NO_CONTEXT: PageContext = { section: 'none', namespaceId: null, caseId: null }

/**
 * PageTitleService — the browser tab title of AgentOS (#2068): `<case> – <namespace> – Coday`, prefixed by an emoji
 * for the live status of the open case, so that tabs open on different cases can be told apart.
 *
 * It is the ONLY writer of the title: no screen sets its own, so none can leave a stale one. The wording is the pure
 * {@link composePageTitle}; this service only feeds it from the URL, the namespace names, the case list and the case
 * titles. A future unread counter would be one more prefix there, not another writer.
 *
 * The 🔵 flag (a case finished while the tab was hidden) is a per-tab boolean, not a counter (see #280): it is raised
 * on RUNNING → IDLE/ERROR of the open case while the tab is hidden, and cleared when the tab becomes visible again or
 * when another case is opened.
 */
@Injectable({ providedIn: 'root' })
export class PageTitleService {
  private readonly router = inject(Router)
  private readonly title = inject(Title)
  private readonly document = inject(DOCUMENT)
  private readonly destroyRef = inject(DestroyRef)
  private readonly injector = inject(Injector)
  private readonly shellContext = inject(ShellContextService)
  private readonly caseState = inject(CaseStateService)
  private readonly caseTitles = inject(CaseTitleStateService)

  private started = false
  private previous: { caseId: string | null; status: string | null } = { caseId: null, status: null }

  private readonly context = signal<PageContext>(NO_CONTEXT)
  private readonly attention = signal(false)

  private readonly openCase = computed(() => {
    const id = this.context().caseId?.toLowerCase()
    return id ? (this.caseState.cases().find((item) => item.id?.toLowerCase() === id) ?? null) : null
  })

  private readonly status = computed(() => this.openCase()?.status ?? null)

  /** The title the tab shows for the current page. */
  readonly pageTitle = computed<string>(() => {
    const context = this.context()
    const openCase = this.openCase()
    const isCase = context.section === 'case'
    // A case listed without a title is "New case": decided here, because CaseTitleStateService answers `unavailable`
    // for a case fetched without title, which would hide it.
    const untitled = isCase && !!openCase && !openCase.title?.trim()
    const caseTitle = isCase && context.caseId && !untitled ? this.caseTitles.titleOf(context.caseId)() : null
    return composePageTitle({
      section: context.section,
      namespaceName: context.namespaceId ? this.shellContext.nameOf(context.namespaceId) : null,
      caseTitle,
      untitled,
      status: this.status(),
      attention: this.attention(),
    })
  })

  /** Starts writing the title. Idempotent: the shell of every AgentOS route calls it, only the first call acts. */
  start(): void {
    if (this.started) return
    this.started = true

    this.context.set(pageContextOf(this.router.parseUrl(this.router.url)))
    const subscription = this.router.events
      .pipe(filter((event): event is NavigationEnd => event instanceof NavigationEnd))
      .subscribe((event) => {
        this.context.set(pageContextOf(this.router.parseUrl(event.urlAfterRedirects)))
      })
    this.destroyRef.onDestroy(() => subscription.unsubscribe())

    const onVisibilityChange = (): void => {
      if (this.document.visibilityState === 'visible') this.attention.set(false)
    }
    if (this.document.defaultView) {
      this.document.addEventListener('visibilitychange', onVisibilityChange)
      this.destroyRef.onDestroy(() => this.document.removeEventListener('visibilitychange', onVisibilityChange))
    }

    effect(
      () => {
        const caseId = this.context().caseId
        const status = this.status()
        untracked(() => this.trackAttention(caseId, status))
      },
      { injector: this.injector }
    )
    effect(() => this.title.setTitle(this.pageTitle()), { injector: this.injector })
  }

  private trackAttention(caseId: string | null, status: string | null): void {
    const previous = this.previous
    this.previous = { caseId, status }
    if (caseId !== previous.caseId) {
      this.attention.set(false)
      return
    }
    const finished = status === CaseStatusEnum.IDLE || status === CaseStatusEnum.ERROR
    if (previous.status === CaseStatusEnum.RUNNING && finished && this.document.visibilityState === 'hidden') {
      this.attention.set(true)
    }
  }
}
