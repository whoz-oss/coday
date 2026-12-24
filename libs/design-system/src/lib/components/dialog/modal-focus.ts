/**
 * Focus mechanic shared by the modal primitives (ds-dialog, ds-modal-panel): tab stops computed by hand, a stack of the
 * modals open now (only the last one holds the focus), Tab trapping and focus containment. Internal: not exported from
 * the library index.
 */

/** What the browser can focus with the keyboard or a click; `tabindex="-1"` is filtered out in `tabStops`. */
const FOCUSABLE =
  'a[href], button:not([disabled]), input:not([disabled]):not([type="hidden"]), select:not([disabled]), textarea:not([disabled]), [tabindex]'

/** The modals rendered now, the last one is the one that holds the focus. */
const openModals: object[] = []

export function pushModal(owner: object): void {
  openModals.push(owner)
}

export function removeModal(owner: object): void {
  const index = openModals.indexOf(owner)
  if (index >= 0) openModals.splice(index, 1)
}

export function isTopModal(owner: object): boolean {
  return openModals[openModals.length - 1] === owner
}

const isRadio = (element: Element | null): element is HTMLInputElement =>
  element instanceof HTMLInputElement && element.type === 'radio'

/**
 * Whether an element is shown: no ancestor up to `boundary` is `display: none` or `visibility: hidden`. Not
 * `getClientRects()` / `offsetParent`: they are always empty under jsdom, which has no layout.
 */
export function isRendered(element: HTMLElement, boundary: HTMLElement): boolean {
  for (let node: HTMLElement | null = element; node; node = node === boundary ? null : node.parentElement) {
    const style = getComputedStyle(node)
    if (style.display === 'none' || style.visibility === 'hidden') return false
  }
  return true
}

/**
 * The tab stops of `root`, in DOM order, as the browser computes them: a radio group is ONE stop (its checked radio,
 * else its first enabled one), and what is disabled, `tabindex="-1"`, hidden, `inert`, `display: none` or inside a
 * disabled fieldset is skipped.
 */
export function tabStops(root: Element | null, panel: HTMLElement): HTMLElement[] {
  if (!root) return []
  const candidates = Array.from(root.querySelectorAll<HTMLElement>(FOCUSABLE)).filter(
    (element) =>
      element.getAttribute('tabindex') !== '-1' &&
      !element.closest('[inert], [hidden], fieldset[disabled]') &&
      isRendered(element, panel)
  )
  const groups = new Map<string, HTMLInputElement>()
  for (const element of candidates) {
    if (!isRadio(element) || !element.name) continue
    const current = groups.get(element.name)
    if (!current || (element.checked && !current.checked)) groups.set(element.name, element)
  }
  return candidates.filter((element) => !isRadio(element) || !element.name || groups.get(element.name) === element)
}

/** Whether `active` is the tab stop `stop`, or a radio of the group that `stop` stands for. */
export const isStop = (stop: HTMLElement, active: Element | null): boolean =>
  stop === active || (isRadio(stop) && isRadio(active) && stop.name !== '' && stop.name === active.name)

/**
 * The browser never moves the focus on Tab here: the modal does, over its own tab stops, so nothing can leave. Only the
 * last modal opened handles the key: a dialog nested in a modal panel bubbles its Tab through the panel, which must
 * neither prevent it nor move the focus.
 */
export function trapTab(event: Event, panel: HTMLElement | undefined, owner: object): void {
  const keyboardEvent = event as KeyboardEvent
  if (!panel || !isTopModal(owner)) return
  keyboardEvent.preventDefault()
  const stops = tabStops(panel, panel)
  if (stops.length === 0) {
    panel.focus()
    return
  }
  const index = stops.findIndex((stop) => isStop(stop, document.activeElement))
  // From outside the stops (the panel itself): Tab goes to the first, Shift+Tab to the last.
  const last = stops.length - 1
  const next = keyboardEvent.shiftKey
    ? index < 0
      ? last
      : (index - 1 + stops.length) % stops.length
    : (index + 1) % stops.length
  stops[next]?.focus()
}

/**
 * Containment: a focus that lands outside the panel (a script, a screen reader) comes back in. Only the last modal
 * opened holds it. With `allowOverlays`, a focus inside a CDK overlay (a Material menu opened from inside the panel)
 * is left alone.
 */
export function contain(
  event: FocusEvent,
  panel: HTMLElement | undefined,
  owner: object,
  options: { allowOverlays: boolean }
): void {
  if (!panel || !isTopModal(owner)) return
  if (event.target instanceof Node && panel.contains(event.target)) return
  if (options.allowOverlays && event.target instanceof Element && event.target.closest('.cdk-overlay-container')) {
    return
  }
  ;(tabStops(panel, panel)[0] ?? panel).focus()
}
