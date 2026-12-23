import * as fs from 'node:fs'
import * as path from 'node:path'

/**
 * WZ-36928 (DS 12): the feedbacks follow one contract (libs/design-system/GUIDELINES.md, "Feedback"). A message about the
 * page or an action is a `ds-notice`, a loading is a `ds-spinner`, an empty or failed place is a `ds-empty-state`. No
 * local banner, callout, placeholder or spinner is left in `apps/` and `libs/`. The text lines that remain (an inline state
 * of a control, a field error, a screen-reader announcer…) are exempted with a reason by an allow-list that only shrinks.
 * `apps/desktop` (Electron static pages with their own markup) is out of this family.
 */
const REPO_ROOT = path.resolve(__dirname, '..', '..', '..')

const SKIPPED_DIRS = new Set(['node_modules', 'dist', '.angular', '.nx', 'coverage', 'desktop'])
const SCANNED_EXTENSIONS = new Set(['.html', '.ts', '.scss'])

function filesUnder(dir: string): string[] {
  const found: string[] = []
  for (const entry of fs.readdirSync(path.join(REPO_ROOT, dir), { withFileTypes: true })) {
    if (SKIPPED_DIRS.has(entry.name)) continue
    const relative = `${dir}/${entry.name}`
    if (entry.isDirectory()) found.push(...filesUnder(relative))
    else if (SCANNED_EXTENSIONS.has(path.extname(entry.name)) && !entry.name.endsWith('.spec.ts')) found.push(relative)
  }
  return found
}

const SOURCES = [...filesUnder('apps'), ...filesUnder('libs')]

const read = (file: string): string => fs.readFileSync(path.join(REPO_ROOT, file), 'utf8')

/** Block comments (JSDoc examples) and line comments are not markup nor code. */
const withoutComments = (text: string): string =>
  text
    .replace(/\/\*[\s\S]*?\*\//g, '')
    .replace(/<!--[\s\S]*?-->/g, '')
    .replace(/^\s*\/\/.*$/gm, '')

const code = (file: string): string => withoutComments(read(file))

const FEEDBACK_FOLDER = 'libs/design-system/src/lib/components/'
const MATERIAL_ADAPTER = 'libs/design-system/src/styles/_material-adapter.scss'

// ── 1. No Material spinner ──────────────────────────────────────────────────────────────────────────────────────────────

const MATERIAL_SPINNER = /mat-spinner|mat-progress-spinner|MatProgressSpinner/

// ── 2. The removed local copies do not come back ───────────────────────────────────────────────────────────────────────

/** A removed copy: a plain substring, or a word-boundary pattern when the word is too common (`callout`). */
const REMOVED_COPIES: readonly (string | RegExp)[] = [
  'class="banner',
  'banner--',
  'step__error',
  'welcome__banner',
  'welcome__preview',
  /\bcallout(--|__|\b)/,
  'state-placeholder',
  'exchange-drawer__error',
  'exchange-content-viewer__save-error',
  'delete-project-dialog__blocked',
  'delete-project-dialog__warning',
  'escalation-banner',
  'shell-loader',
  'app-loader-spin',
  'cd-spin',
  // WZ-36968 (DS 12b): the AgentOS and cockpit lines moved onto the primitives.
  'settings-table__status',
  'settings-table__error',
  'action-feedback--',
  'case-chat__execution-notice--',
  'case-chat-tool-spin',
]

// ── 3. A spinning animation has an owner ───────────────────────────────────────────────────────────────────────────────

const SPINNER_OWNERS: Readonly<Record<string, string>> = {
  'libs/design-system/src/lib/components/spinner/spinner.component.scss': 'the ds-spinner primitive',
  'libs/design-system/src/lib/components/status/status.component.scss': 'ds-status spinning icon',
  'libs/design-system/src/styles/_primitives.scss': 'dsButton loading state',
  'apps/factory-cockpit/src/styles.scss': 'sf-spin: state icon of the run card (WZ-36979, panels and cards)',
  'libs/agentos-ui/src/lib/components/case-status-glyph/case-status-glyph.component.scss': 'status glyph of a case',
  'libs/agentos-ui/src/lib/components/composer-attachments/composer-attachments.component.scss':
    'icon spin inside a control',
  'libs/agentos-ui/src/lib/components/list-footer/list-footer.component.scss': 'icon spin inside a control',
  'libs/agentos-ui/src/lib/components/voice-recorder/voice-recorder.component.scss': 'icon spin inside a control',
}

// ── 4. A feedback line has an owner ─────────────────────────────────────────────────────────────────────────────────────

const AGENTOS = 'libs/agentos-ui/src/lib/components'
const COCKPIT = 'apps/factory-cockpit/src/app/features'

/** `<name>/<name>.component.html` of an AgentOS component. */
const agentosHtml = (name: string): string => `${AGENTOS}/${name}/${name}.component.html`

/**
 * Feedback lines that are not this family, each with its reason (`role="alert"` / `role="status"` on a p, div, section or
 * span). The list only shrinks: a migrated file must be removed from it (see the stale-entry test).
 */
const EXEMPT_FEEDBACK: Readonly<Record<string, string>> = {
  'apps/client/src/app/app.html': 'root loader: the container is the live region of its decorative spinner',
  [`${COCKPIT}/session/session-page.component.html`]: 'rename field error (DS 11, fields)',
  [`${COCKPIT}/session/action-bar/action-bar.component.html`]: 'processing blocker of the action bar (WZ-36979)',
  [`${COCKPIT}/workflows/workflow-detail-page.component.html`]:
    'validation and dirty lines of the save form (DS 11, fields)',
  [agentosHtml('agent-activity')]: 'screen-reader announcer',
  [agentosHtml('agent-config-form')]: 'field error (DS 11, fields)',
  [agentosHtml('audio-message')]: 'inline state of the voice message player',
  [agentosHtml('auth-settings-all-scopes')]: 'inline state of a row action (Waiting for authorization)',
  [agentosHtml('case-chat')]: 'copy announcer (screen reader) and handoff marker of the timeline',
  [agentosHtml('case-drawer')]: 'rename field error and screen-reader announcer',
  [agentosHtml('composer-attachments')]: 'inline state of the composer control',
  [agentosHtml('composer-status')]: 'inline state of the composer control',
  [agentosHtml('cost-pause-card')]: 'the lead of a decision card is the alert of the pause',
  [agentosHtml('exchange-content-viewer')]:
    'saving state of the header, waiting line (the container is the live region of its decorative spinner), link field error (DS 11)',
  [agentosHtml('exchange-drawer')]:
    'preparing line: the container is the live region of its decorative spinner; name field error (DS 11); screen-reader announcer',
  [agentosHtml('list-footer')]: 'inline state of a control',
  [agentosHtml('message-actions')]: 'inline feedback of a control (Copied)',
  [agentosHtml('message-image')]: 'placeholder of an image that loads',
  [agentosHtml('selection-composer')]: 'limit message of the composer field (DS 11, fields)',
  [agentosHtml('share-offer-banner')]: 'an offer with actions, not a feedback',
  [agentosHtml('user-group-form')]: 'live region of the limit field error (DS 11, fields)',
  [agentosHtml('voice-recorder')]: 'inline state of a control',
}

const FEEDBACK_ELEMENT = /<(?:p|div|section|span)\b[^<>]*?\brole="(?:alert|status)"/

/** A hand-made feedback line: a live region on a plain element. */
function hasFeedbackLine(file: string): boolean {
  return FEEDBACK_ELEMENT.test(code(file))
}

// ── 5. Snackbars stay on the shared Material adapter ───────────────────────────────────────────────────────────────────

// ── 6. ds-empty-state has a heading, not a title ───────────────────────────────────────────────────────────────────────

const EMPTY_STATE_TITLE = /<ds-empty-state\b[^>]*?\s\[?title\]?=/

describe('one feedback contract, no local copy', () => {
  it('scans the sources of apps/ and libs/', () => {
    expect(SOURCES.length).toBeGreaterThan(100)
  })

  it('uses no Material spinner', () => {
    const offenders = SOURCES.filter((file) => MATERIAL_SPINNER.test(code(file)))
    expect(offenders).toEqual([])
  })

  it.each(REMOVED_COPIES)('has no `%s` left (a local banner, callout, placeholder or spinner)', (copy) => {
    const offenders = SOURCES.filter((file) =>
      typeof copy === 'string' ? code(file).includes(copy) : copy.test(code(file))
    )
    expect(offenders).toEqual([])
  })

  it('animates a rotation only in the spinner owners', () => {
    const offenders = SOURCES.filter(
      (file) => SPINNER_OWNERS[file] === undefined && /rotate\(360deg\)/.test(code(file))
    )
    expect(offenders).toEqual([])
  })

  it('has no stale spinner owner', () => {
    const stale = Object.keys(SPINNER_OWNERS).filter((file) => !/rotate\(360deg\)/.test(code(file)))
    expect(stale).toEqual([])
  })

  it('has a feedback owner for every hand-made feedback line outside the design system', () => {
    const offenders = SOURCES.filter(
      (file) => !file.startsWith(FEEDBACK_FOLDER) && EXEMPT_FEEDBACK[file] === undefined && hasFeedbackLine(file)
    )
    expect(offenders).toEqual([])
  })

  it('has no stale exempt feedback entry (the list only shrinks)', () => {
    const stale = Object.keys(EXEMPT_FEEDBACK).filter((file) => !SOURCES.includes(file) || !hasFeedbackLine(file))
    expect(stale).toEqual([])
  })

  it('gives a reason to every exemption', () => {
    for (const [file, reason] of Object.entries(EXEMPT_FEEDBACK)) {
      expect({ file, reason: reason.trim() }).not.toEqual({ file, reason: '' })
    }
    for (const [file, reason] of Object.entries(SPINNER_OWNERS)) {
      expect({ file, reason: reason.trim() }).not.toEqual({ file, reason: '' })
    }
  })

  it('keeps the snackbar override in the Material adapter only', () => {
    const owners = SOURCES.filter((file) => /snack-bar-overrides/.test(code(file)))
    expect(owners).toEqual([MATERIAL_ADAPTER])
  })

  it('opens every snackbar without a panelClass', () => {
    const snackBarUsers = SOURCES.filter((file) => file.endsWith('.ts') && /inject\(MatSnackBar\)/.test(code(file)))
    expect(snackBarUsers.length).toBeGreaterThan(0)
    expect(snackBarUsers.filter((file) => /panelClass/.test(code(file)))).toEqual([])
  })

  it('gives no ds-empty-state a title (its main line is the heading)', () => {
    const offenders = SOURCES.filter((file) => EMPTY_STATE_TITLE.test(code(file)))
    expect(offenders).toEqual([])
  })

  it('ships the three primitives', () => {
    const component = (file: string): string => read(`libs/design-system/src/lib/components/${file}`)
    expect(component('notice/notice.component.ts')).toContain("selector: 'ds-notice'")
    expect(component('spinner/spinner.component.ts')).toContain("selector: 'ds-spinner'")
    expect(component('empty-state/empty-state.component.ts')).toContain("selector: 'ds-empty-state'")
  })
})
