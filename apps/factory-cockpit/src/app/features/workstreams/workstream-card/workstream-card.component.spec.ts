import { ComponentFixture, TestBed } from '@angular/core/testing'
import { signal } from '@angular/core'
import { provideRouter } from '@angular/router'
import { FactoryStore } from '../../../core/factory.store'
import { FactoryRun, StopFeedback, WorkstreamView } from '../../../core/models'
import { WorkstreamActionEvent, WorkstreamCardComponent } from './workstream-card.component'
import { of } from 'rxjs'

function createRun(overrides: Partial<FactoryRun> = {}): FactoryRun {
  const id = overrides.id ?? 'wf-1'
  const costUsd = overrides.costUsd === undefined ? 1.5 : overrides.costUsd
  // The card reads the nested run summary first (run.run), so tokens must feed it too.
  const tokens = overrides.tokens === undefined ? 1000 : overrides.tokens
  return {
    id,
    governed: true,
    title: `Run ${id}`,
    project: 'ns-1',
    namespaceId: 'ns-1',
    status: 'working',
    costUsd,
    durationSec: 90,
    tokens,
    phases: [],
    run: {
      id,
      workflow: `wf-${id}`,
      status: 'running',
      // The run-card status chip is driven by `cardState` (as the real mappers set it).
      cardState: overrides.status === 'working' || overrides.status === undefined ? 'running' : 'pending',
      goal: 'Do the real thing',
      costUsd,
      unknownCostCount: 0,
      durationSec: 90,
      tokens,
      phases: [],
    },
    ...overrides,
  }
}

const storeStub = {
  session: jest.fn().mockReturnValue(undefined),
  openSupervisorCase: jest.fn().mockReturnValue(of(null)),
  restoreSupervisorCase: jest.fn().mockReturnValue(undefined),
  stopFeedback: signal<StopFeedback | null>(null),
}

describe('WorkstreamCardComponent', () => {
  let fixture: ComponentFixture<WorkstreamCardComponent>

  async function setup(workstream: WorkstreamView): Promise<HTMLElement> {
    await TestBed.configureTestingModule({
      imports: [WorkstreamCardComponent],
      providers: [provideRouter([]), { provide: FactoryStore, useValue: storeStub }],
    }).compileComponents()
    fixture = TestBed.createComponent(WorkstreamCardComponent)
    fixture.componentRef.setInput('workstream', workstream)
    fixture.detectChanges()
    return fixture.nativeElement as HTMLElement
  }

  it('renders the workstream title, run count and total cost, without the namespace id', async () => {
    const host = await setup({
      namespaceId: '0f8c1d2e-3a4b-4c5d-8e6f-7a8b9c0d1e2f',
      title: 'Alpha',
      runs: [createRun({ id: 'wf-1', costUsd: 1.5 }), createRun({ id: 'wf-2', costUsd: 2.5 })],
    })

    expect(host.querySelector('.title')?.textContent?.trim()).toBe('Alpha')
    expect(host.querySelector('.namespace-id')).toBeNull()
    expect(host.textContent).not.toContain('0f8c1d2e-3a4b-4c5d-8e6f-7a8b9c0d1e2f')
    expect(host.querySelector('.count')?.textContent).toContain('2 runs')
    expect(host.querySelector('.cost')?.textContent).toContain('$4.00')
  })

  it('links the title to the AgentOS namespace home in a new tab', async () => {
    const host = await setup({ namespaceId: 'ns-a', title: 'Alpha', runs: [createRun()] })

    const link = host.querySelector<HTMLAnchorElement>('.title a.title-link')
    expect(link?.getAttribute('href')).toBe('/agentos/home?ns=ns-a')
    expect(link?.getAttribute('target')).toBe('_blank')
    expect(link?.getAttribute('rel')).toContain('noopener')
  })

  it('renders the unassigned group title as plain text, without link', async () => {
    const host = await setup({ namespaceId: 'unassigned', title: 'No namespace', runs: [createRun()] })

    expect(host.querySelector('.title')?.textContent?.trim()).toBe('No namespace')
    expect(host.querySelector('.title a')).toBeNull()
  })

  it('hides the heading but keeps the runs when showHeader is false', async () => {
    const host = await setup({
      namespaceId: 'ns-a',
      title: 'Alpha',
      runs: [createRun({ id: 'wf-1' }), createRun({ id: 'wf-2' })],
    })
    fixture.componentRef.setInput('showHeader', false)
    fixture.detectChanges()

    expect(host.querySelector('.workstream-head')).toBeNull()
    expect(host.querySelectorAll('sf-run-card').length).toBe(2)
    expect(host.querySelector('.workstream')?.getAttribute('role')).toBe('region')
  })

  it('keeps the workstream total lower-bound when one run analytics are unavailable, never collapsing to —', async () => {
    const host = await setup({
      namespaceId: 'ns-a',
      title: 'Alpha',
      runs: [createRun({ id: 'known', costUsd: 1.5 }), createRun({ id: 'unavailable', costUsd: null })],
    })

    // The known run is summed; the unavailable one is one lower-bound unit, so the total is ≥ $1.50.
    expect(host.querySelector('.cost')?.textContent?.trim()).toBe('≥ $1.50')
  })

  it('shows — for the workstream total only when no run has a known cost', async () => {
    const host = await setup({
      namespaceId: 'ns-a',
      title: 'Alpha',
      runs: [createRun({ id: 'a', costUsd: null }), createRun({ id: 'b', costUsd: null })],
    })

    expect(host.querySelector('.cost')?.textContent?.trim()).toBe('—')
  })

  it('aggregates the workstream tokens and marks them as a lower bound when a run has none', async () => {
    const host = await setup({
      namespaceId: 'ns-a',
      title: 'Alpha',
      runs: [
        createRun({ id: 'wf-1', costUsd: 1.5, tokens: 1000 }),
        createRun({ id: 'wf-2', costUsd: 2.5, tokens: 2_000_000 }),
        createRun({ id: 'wf-3', costUsd: 0, tokens: null }),
      ],
    })

    expect(host.querySelector('.tokens')?.textContent?.replace(/\s+/g, ' ').trim()).toBe('≥ 2.0M tokens')
  })

  it('does NOT render any overall state/working badge in the workstream header', async () => {
    const host = await setup({
      namespaceId: 'ns-a',
      title: 'Alpha',
      runs: [createRun({ id: 'wf-1', status: 'working' })],
    })

    const header = host.querySelector('.workstream-head')
    expect(header?.querySelector('sf-status-chip')).toBeNull()
    expect(header?.textContent).not.toContain('working')
  })

  it('keeps independent run statuses inside each run card', async () => {
    const host = await setup({
      namespaceId: 'ns-a',
      title: 'Alpha',
      runs: [
        createRun({ id: 'wf-1', status: 'working' }),
        createRun({ id: 'wf-2', status: 'idle' }),
        createRun({ id: 'wf-3', status: 'destroyed' }),
      ],
    })

    // Statuses live on the run cards only: one state line per card, driven by cardState.
    const states = Array.from(host.querySelectorAll('sf-run-card')).map(
      (card) => card.querySelector('.state-label')?.textContent?.trim() ?? ''
    )
    expect(states).toEqual(['Running', 'Waiting', 'Destroyed'])
  })

  it('exposes accessible aria-labels for the workstream and its runs', async () => {
    const host = await setup({
      namespaceId: 'ns-a',
      title: 'Alpha',
      runs: [createRun({ id: 'wf-1', title: 'Nightly build' })],
    })

    const region = host.querySelector('.workstream')
    expect(region?.getAttribute('role')).toBe('region')
    expect(region?.getAttribute('aria-label')).toBe('Workstream Alpha')

    const card = host.querySelector('sf-run-card .card')
    expect(card?.getAttribute('aria-label')).toContain('Run Nightly build')
  })

  it('bubbles run actions with the exact run id', async () => {
    const host = await setup({
      namespaceId: 'ns-a',
      title: 'Alpha',
      runs: [createRun({ id: 'wf-42', title: 'Shared title' })],
    })
    const events: WorkstreamActionEvent[] = []
    fixture.componentInstance.action.subscribe((event) => events.push(event))

    // Remove lives in the ⋮ menu, which renders in the CDK overlay once opened.
    host.querySelector<HTMLButtonElement>('[data-run-menu]')?.click()
    fixture.detectChanges()
    await fixture.whenStable()
    fixture.detectChanges()
    const remove = Array.from(document.querySelectorAll<HTMLElement>('.mat-mdc-menu-item')).find((item) =>
      (item.textContent ?? '').trim().endsWith('Remove')
    )
    remove?.click()

    expect(events).toEqual([{ runId: 'wf-42', action: 'remove' }])
  })
})
