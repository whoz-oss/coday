import { fakeAsync, TestBed, tick } from '@angular/core/testing'
import { signal } from '@angular/core'
import {
  CaseWorkspaceViewStatusEnum,
  ExchangeDiffFile,
  ExchangeDiffFileStatusEnum as Status,
} from '@whoz-oss/agentos-api-client'
import { BehaviorSubject, of, Subject, throwError } from 'rxjs'
import {
  CaseGitChangesStateService,
  changedFileCount,
  GIT_CHANGES_REFRESH_DEBOUNCE_MS,
} from './case-git-changes-state.service'
import { CaseWorkspaceService, WorkspaceState } from './case-workspace.service'
import { ExchangeEnvironment, ExchangeEnvironmentService } from './exchange-environment.service'
import { ExchangeStateService } from './exchange-state.service'

const file = (path: string, status: Status = Status.MODIFIED): ExchangeDiffFile => ({
  path,
  status,
  untracked: status === Status.UNTRACKED,
})

const environment = (files: ExchangeDiffFile[], overrides: Partial<ExchangeEnvironment> = {}): ExchangeEnvironment => ({
  equipped: true,
  status: CaseWorkspaceViewStatusEnum.READY,
  changes: { additions: 0, deletions: 0, base: 'main', files },
  ...overrides,
})

const ready: WorkspaceState = { view: { equipped: true, status: CaseWorkspaceViewStatusEnum.READY } }

describe('changedFileCount', () => {
  it('counts one per path, whatever the status, and not the lines', () => {
    const view = environment([
      file('a.ts', Status.ADDED),
      file('b.ts', Status.MODIFIED),
      file('c.ts', Status.DELETED),
      file('d.ts', Status.UNTRACKED),
      file('e.ts', Status.TYPE_CHANGED),
      file('f.ts', Status.CONFLICTED),
    ])
    view.changes!.additions = 120
    view.changes!.deletions = 80

    expect(changedFileCount(view)).toBe(6)
  })

  it('is 0 for a clean workspace', () => {
    expect(changedFileCount(environment([]))).toBe(0)
  })

  it.each([
    ['not equipped', environment([file('a.ts')], { equipped: false })],
    ['not READY', environment([file('a.ts')], { status: CaseWorkspaceViewStatusEnum.PREPARING })],
    ['without status', environment([file('a.ts')], { status: undefined })],
    ['in error', environment([file('a.ts')], { error: 'git failed' })],
    ['without changes', environment([], { changes: undefined })],
  ])('is null when the workspace is %s', (_label, view) => {
    expect(changedFileCount(view)).toBeNull()
  })

  it('is null without a view', () => {
    expect(changedFileCount(null)).toBeNull()
    expect(changedFileCount(undefined)).toBeNull()
  })
})

describe('CaseGitChangesStateService', () => {
  let service: CaseGitChangesStateService
  let manifestVersion: ReturnType<typeof signal<number>>
  let workspaces: { unavailable: boolean; watch: jest.Mock }
  let environments: { get: jest.Mock }

  beforeEach(() => {
    manifestVersion = signal(0)
    workspaces = { unavailable: false, watch: jest.fn().mockReturnValue(of(ready)) }
    environments = { get: jest.fn().mockReturnValue(of(environment([file('a.ts'), file('b.ts')]))) }
    TestBed.configureTestingModule({
      providers: [
        CaseGitChangesStateService,
        { provide: CaseWorkspaceService, useValue: workspaces },
        { provide: ExchangeEnvironmentService, useValue: environments },
        { provide: ExchangeStateService, useValue: { caseManifestVersion: manifestVersion } },
      ],
    })
    service = TestBed.inject(CaseGitChangesStateService)
  })

  afterEach(() => TestBed.resetTestingModule())

  /** Binds the case and lets the effects of the state run. */
  function bind(caseId: string | null, drawerOpen = false): void {
    service.bind(caseId, drawerOpen)
    TestBed.tick()
  }

  it('has no count before a case is bound', () => {
    TestBed.tick()
    expect(service.count()).toBeNull()
    expect(environments.get).not.toHaveBeenCalled()
  })

  it('counts the changed files of a READY Git case, read once when it opens', fakeAsync(() => {
    bind('c-1')
    tick(GIT_CHANGES_REFRESH_DEBOUNCE_MS * 4)

    expect(service.count()).toBe(2)
    expect(environments.get).toHaveBeenCalledTimes(1)
    expect(environments.get).toHaveBeenCalledWith({ id: 'c-1' })
  }))

  it('shows 0 for a clean workspace, which the template hides', fakeAsync(() => {
    environments.get.mockReturnValue(of(environment([])))
    bind('c-1')
    expect(service.count()).toBe(0)
  }))

  it.each([
    ['not equipped', { view: { equipped: false } }],
    ['not READY', { view: { equipped: true, status: CaseWorkspaceViewStatusEnum.PREPARING } }],
    ['unreadable', { view: null, errorStatus: 403 }],
  ])(
    'has no count and asks nothing while the case is %s',
    fakeAsync((_label: string, state: WorkspaceState) => {
      workspaces.watch.mockReturnValue(of(state))
      bind('c-1')
      tick(GIT_CHANGES_REFRESH_DEBOUNCE_MS * 4)

      expect(service.count()).toBeNull()
      expect(environments.get).not.toHaveBeenCalled()
    })
  )

  it('starts counting once the workspace becomes READY', fakeAsync(() => {
    const states = new BehaviorSubject<WorkspaceState>({
      view: { equipped: true, status: CaseWorkspaceViewStatusEnum.PREPARING },
    })
    workspaces.watch.mockReturnValue(states)
    bind('c-1')
    expect(service.count()).toBeNull()
    expect(environments.get).not.toHaveBeenCalled()

    states.next(ready)

    expect(service.count()).toBe(2)
    expect(environments.get).toHaveBeenCalledTimes(1)
  }))

  it('has no count and asks nothing on an instance without Git workspaces', fakeAsync(() => {
    workspaces.unavailable = true
    bind('c-1')
    tick(GIT_CHANGES_REFRESH_DEBOUNCE_MS * 4)

    expect(service.count()).toBeNull()
    expect(workspaces.watch).not.toHaveBeenCalled()
    expect(environments.get).not.toHaveBeenCalled()
  }))

  it('has no count when the environment reports an error', fakeAsync(() => {
    environments.get.mockReturnValue(of(environment([file('a.ts')], { error: 'git failed' })))
    bind('c-1')
    expect(service.count()).toBeNull()
  }))

  it.each([403, 404, 409, 500])(
    'has no count when the request fails with %s',
    fakeAsync((status: number) => {
      environments.get.mockReturnValue(throwError(() => ({ status })))
      bind('c-1')
      tick(GIT_CHANGES_REFRESH_DEBOUNCE_MS * 4)

      expect(service.count()).toBeNull()
    })
  )

  it('tries again at the next trigger after a failure', fakeAsync(() => {
    environments.get.mockReturnValueOnce(throwError(() => ({ status: 500 })))
    bind('c-1')
    expect(service.count()).toBeNull()

    manifestVersion.update((version) => version + 1)
    TestBed.tick()
    tick(GIT_CHANGES_REFRESH_DEBOUNCE_MS)

    expect(service.count()).toBe(2)
  }))

  it('reads again once after a burst of file changes, and shows the new count', fakeAsync(() => {
    bind('c-1')
    expect(environments.get).toHaveBeenCalledTimes(1)
    environments.get.mockReturnValue(of(environment([file('a.ts'), file('b.ts'), file('c.ts')])))

    manifestVersion.update((version) => version + 1)
    TestBed.tick()
    tick(GIT_CHANGES_REFRESH_DEBOUNCE_MS / 2)
    manifestVersion.update((version) => version + 1)
    TestBed.tick()
    expect(environments.get).toHaveBeenCalledTimes(1)
    tick(GIT_CHANGES_REFRESH_DEBOUNCE_MS)

    expect(environments.get).toHaveBeenCalledTimes(2)
    expect(service.count()).toBe(3)
  }))

  it('reads again when the drawer closes, and not when it opens', fakeAsync(() => {
    bind('c-1')
    expect(environments.get).toHaveBeenCalledTimes(1)

    bind('c-1', true)
    tick(GIT_CHANGES_REFRESH_DEBOUNCE_MS * 4)
    expect(environments.get).toHaveBeenCalledTimes(1)

    bind('c-1', false)
    tick(GIT_CHANGES_REFRESH_DEBOUNCE_MS)
    expect(environments.get).toHaveBeenCalledTimes(2)
  }))

  it('does not poll', fakeAsync(() => {
    bind('c-1')
    tick(10 * 60 * 1000)

    expect(environments.get).toHaveBeenCalledTimes(1)
  }))

  it('drops the count of the previous case at once, and ignores its late answer', fakeAsync(() => {
    const late = new Subject<ExchangeEnvironment>()
    environments.get.mockImplementation(({ id }: { id: string }) =>
      id === 'c-1' ? of(environment([file('a.ts'), file('b.ts')])) : late
    )
    bind('c-1')
    expect(service.count()).toBe(2)

    bind('c-2')
    // Nothing of c-1 shows while c-2 is being read.
    expect(service.count()).toBeNull()

    late.next(environment([file('z.ts')]))
    expect(service.count()).toBe(1)
  }))

  it('does not show the count of a case read late for the one that was left', fakeAsync(() => {
    const pending = new Subject<ExchangeEnvironment>()
    environments.get.mockImplementation(({ id }: { id: string }) =>
      id === 'c-1' ? pending : of(environment([file('x.ts')]))
    )
    bind('c-1')
    bind('c-2')
    expect(service.count()).toBe(1)

    pending.next(environment([file('1'), file('2'), file('3')]))

    expect(service.count()).toBe(1)
  }))

  it('has no count without a case', fakeAsync(() => {
    bind('c-1')
    expect(service.count()).toBe(2)

    bind(null)

    expect(service.count()).toBeNull()
  }))
})
