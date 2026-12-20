import type { CheckState, SetupView } from './models'

/** The one line shown above the "Ready to run?" list: what is left to do, in plain words. */
export function setupSummary(view: SetupView | null): string {
  if (!view) return 'Checking…'
  const problems = view.checks.filter((c) => c.state === 'MISSING').length
  const unknown = view.checks.filter((c) => c.state === 'UNKNOWN').length
  if (problems > 0) return problems === 1 ? '1 thing to fix' : `${problems} things to fix`
  if (unknown > 0)
    return unknown === 1
      ? 'Ready, 1 thing could not be checked yet'
      : `Ready, ${unknown} things could not be checked yet`
  return 'Ready to run'
}

/** Material icon and tag class of a check state. */
export function setupIcon(state: CheckState): { icon: string; tag: string; text: string } {
  switch (state) {
    case 'OK':
      return { icon: 'check_circle', tag: 'ok', text: 'OK' }
    case 'MISSING':
      return { icon: 'error', tag: 'bad', text: 'To fix' }
    default:
      return { icon: 'help', tag: 'neutral', text: 'Not checked yet' }
  }
}

/** The notice after Start: the watch is started either way, the problems are only named. */
export function startNotice(view: SetupView | null): string {
  const problems = view?.checks.filter((c) => c.state === 'MISSING').length ?? 0
  if (problems === 0) return 'Watch started.'
  return `Watch started, but ${problems === 1 ? '1 thing is' : `${problems} things are`} still to fix: see "Ready to run?" above.`
}
