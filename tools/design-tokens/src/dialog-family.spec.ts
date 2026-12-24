import * as fs from 'node:fs'
import * as path from 'node:path'

/**
 * WZ-36925 (DS 09): every modal dialog follows one contract (libs/design-system/GUIDELINES.md, "Dialogs"). The in-place
 * dialogs are drawn by `ds-dialog`; the Material dialogs keep Material as their engine and open with `dsDialogSize`.
 * A modal panel sliding from an edge (mobile drawer, bottom sheet) is `ds-modal-panel`, which shares the focus mechanic of
 * `ds-dialog` (WZ-36979).
 * No hand-made modal, no local backdrop or surface is left in `apps/` and `libs/`. `apps/desktop` (Electron static pages
 * with their own markup) is out of this family.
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

const DIALOG_FOLDER = 'libs/design-system/src/lib/components/dialog/'
const MODAL_PANEL_FOLDER = 'libs/design-system/src/lib/components/modal-panel/'

/** Block comments (JSDoc examples) and line comments are not markup nor code. */
const withoutComments = (text: string): string =>
  text
    .replace(/\/\*[\s\S]*?\*\//g, '')
    .replace(/<!--[\s\S]*?-->/g, '')
    .replace(/^\s*\/\/.*$/gm, '')

// ── 1. A modal is `ds-dialog` or `ds-modal-panel`, or exempted with a reason ───────────────────────────────────────────────

const EXEMPT_MODAL: Readonly<Record<string, string>> = {}

// ── 2. The dialog surface and backdrop have one owner ───────────────────────────────────────────────────────────────

const SURFACE_OWNERS = ['libs/design-system/src/styles/_material-adapter.scss']

const EXEMPT_SURFACE: Readonly<Record<string, string>> = {
  'apps/client/src/app/welcome/welcome.component.scss': 'the Welcome card is a page card, not a dialog (DS 06)',
  'libs/agentos-ui/src/lib/components/case-settings/case-settings.component.scss':
    'mobile dim behind the non-modal composer settings sheet: the focus stays in the composer, not a dialog (DS 16)',
  'libs/agentos-ui/src/lib/components/composer-project-picker/composer-project-picker.component.scss':
    'mobile dim behind the non-modal project picker sheet: the focus stays in the composer, not a dialog (DS 16)',
}

/** The token definitions of a skin (colors.scss) and the contract documentation are not usages. */
function surfaceUsages(file: string): boolean {
  if (file.endsWith('colors.scss') || file.endsWith('_contract.scss')) return false
  return /var\(--color-(overlay|modal-)/.test(withoutComments(read(file)))
}

// ── 3. A Material dialog is opened with the shared sizes ─────────────────────────────────────────────────────────────

const EXEMPT_MAT_DIALOG: Readonly<Record<string, string>> = {
  'libs/agentos-ui/src/lib/components/exchange-environment/exchange-environment.component.ts':
    'full-size diff viewer, keeps its own geometry',
  'libs/agentos-ui/src/lib/components/exchange-content-viewer/exchange-content-viewer.component.ts':
    'full-viewport HTML viewer, keeps its own geometry',
}

/** `this.dialog.open(...)`, `this.dialog\n.open<...>(...)`: an opening of an injected MatDialog. */
const MAT_DIALOG_OPEN = /\bthis\.dialog\s*\.open\b|\bdialog\s*\n\s*\.open\b/g

function matDialogOpenings(file: string): { opens: number; sized: number } {
  const text = withoutComments(read(file))
  if (!/inject\(MatDialog\)/.test(text)) return { opens: 0, sized: 0 }
  return {
    opens: (text.match(MAT_DIALOG_OPEN) ?? []).length,
    sized: (text.match(/\.\.\.dsDialogSize\(/g) ?? []).length,
  }
}

describe('one dialog contract, no local copy', () => {
  it('scans the sources of apps/ and libs/', () => {
    expect(SOURCES.length).toBeGreaterThan(100)
  })

  it('has a reason for every exemption', () => {
    for (const [key, reason] of [
      ...Object.entries(EXEMPT_MODAL),
      ...Object.entries(EXEMPT_SURFACE),
      ...Object.entries(EXEMPT_MAT_DIALOG),
    ]) {
      expect({ key, reason: reason.trim() }).not.toEqual({ key, reason: '' })
    }
  })

  it('draws aria-modal only in ds-dialog and ds-modal-panel, or in an exempted non-dialog panel', () => {
    const offenders = SOURCES.filter(
      (file) =>
        !file.startsWith(DIALOG_FOLDER) &&
        !file.startsWith(MODAL_PANEL_FOLDER) &&
        EXEMPT_MODAL[file] === undefined &&
        /aria-modal/.test(withoutComments(read(file)))
    )
    expect(offenders).toEqual([])
  })

  it('draws no dialog backdrop or surface outside ds-dialog, ds-modal-panel and the Material adapter', () => {
    const offenders = SOURCES.filter(
      (file) =>
        !file.startsWith(DIALOG_FOLDER) &&
        !file.startsWith(MODAL_PANEL_FOLDER) &&
        !SURFACE_OWNERS.includes(file) &&
        EXEMPT_SURFACE[file] === undefined &&
        surfaceUsages(file)
    )
    expect(offenders).toEqual([])
  })

  it('opens every Material dialog with dsDialogSize, unless it is a full-size viewer', () => {
    const offenders = SOURCES.filter((file) => file.endsWith('.ts') && EXEMPT_MAT_DIALOG[file] === undefined)
      .map((file) => ({ file, ...matDialogOpenings(file) }))
      .filter(({ opens, sized }) => opens > 0 && sized < opens)
      .map(({ file, opens, sized }) => `${file}: ${opens} opening(s), ${sized} with dsDialogSize`)
    expect(offenders).toEqual([])
  })

  it('finds the Material dialog openings of the cockpit', () => {
    const openings = SOURCES.filter((file) => file.endsWith('.ts')).reduce(
      (total, file) => total + matDialogOpenings(file).opens,
      0
    )
    expect(openings).toBeGreaterThanOrEqual(6)
  })

  it('has no dead confirm-dialog-panel rule in the client styles', () => {
    expect(read('apps/client/src/styles.scss')).not.toContain('confirm-dialog-panel')
  })

  it('ships the reference primitives', () => {
    const component = (file: string): string => read(`libs/design-system/src/lib/components/${file}`)
    expect(component('dialog/dialog.component.ts')).toContain("selector: 'ds-dialog'")
    expect(component('modal-panel/modal-panel.component.ts')).toContain("selector: 'ds-modal-panel'")
    expect(component('confirm-dialog/confirm-dialog.component.ts')).toContain("selector: 'ds-confirm-dialog'")
    expect(component('confirm-dialog/confirm-dialog.component.html')).toContain('<ds-dialog')
  })
})
