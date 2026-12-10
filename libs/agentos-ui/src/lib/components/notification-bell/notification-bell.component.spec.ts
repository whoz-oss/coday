import { signal } from '@angular/core'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { provideRouter, Router } from '@angular/router'
import { NotificationItem } from '@whoz-oss/agentos-api-client'
import { NotificationInboxStateService } from '../../services/notification-inbox-state.service'
import { TabCoordinatorService } from '../../services/tab-coordinator.service'
import { NotificationBellComponent } from './notification-bell.component'

describe('NotificationBellComponent', () => {
  let fixture: ComponentFixture<NotificationBellComponent>
  let inbox: {
    unreadCount: ReturnType<typeof signal<number>>
    items: ReturnType<typeof signal<NotificationItem[]>>
    hasMore: ReturnType<typeof signal<boolean>>
    loading: ReturnType<typeof signal<boolean>>
    open: ReturnType<typeof signal<boolean>>
    start: jest.Mock
    setOpen: jest.Mock
    markRead: jest.Mock
    markAllRead: jest.Mock
    loadMore: jest.Mock
    delete: jest.Mock
  }
  let navigate: jest.SpyInstance
  let tabCoordinator: {
    findTabForNamespace: jest.Mock
    isCurrentTab: jest.Mock
    broadcastNavigate: jest.Mock
  }

  const caseId = 'case-1'
  const namespaceId = 'ns-1'

  const item = (id: string, overrides: Partial<NotificationItem> = {}): NotificationItem => ({
    id,
    typeId: 'case.added',
    title: 'Added to a case',
    createdAt: new Date(Date.now() - 5 * 60_000).toISOString(),
    expiresAt: '2099-01-01T00:00:00Z',
    entity: { type: 'Case', id: caseId },
    variables: { caseTitle: 'Quarterly plan', namespaceId, initiatorName: 'Ada Lovelace', role: 'MEMBER' },
    ...overrides,
  })

  const element = (): HTMLElement => fixture.nativeElement as HTMLElement
  const button = (): HTMLButtonElement => element().querySelector('.notification-bell__button') as HTMLButtonElement
  const render = (): void => fixture.detectChanges()

  /** Opens the panel the way a click does: the state holds `open`, which the template reads. */
  function openPanel(): void {
    inbox.setOpen.mockImplementation((open: boolean) => inbox.open.set(open))
    button().click()
    render()
  }

  beforeEach(() => {
    inbox = {
      unreadCount: signal(0),
      items: signal<NotificationItem[]>([]),
      hasMore: signal(false),
      loading: signal(false),
      open: signal(false),
      start: jest.fn(),
      setOpen: jest.fn((open: boolean) => inbox.open.set(open)),
      markRead: jest.fn(),
      markAllRead: jest.fn(),
      loadMore: jest.fn(),
      delete: jest.fn(),
    }
    // Another tab owns the namespace: the cross-tab navigation of the Companion would only broadcast to it.
    tabCoordinator = {
      findTabForNamespace: jest.fn().mockReturnValue('other-tab'),
      isCurrentTab: jest.fn().mockReturnValue(false),
      broadcastNavigate: jest.fn(),
    }
    TestBed.configureTestingModule({
      imports: [NotificationBellComponent],
      providers: [
        provideRouter([]),
        { provide: NotificationInboxStateService, useValue: inbox },
        { provide: TabCoordinatorService, useValue: tabCoordinator },
      ],
    })
    navigate = jest.spyOn(TestBed.inject(Router), 'navigate').mockResolvedValue(true)
    fixture = TestBed.createComponent(NotificationBellComponent)
  })

  afterEach(() => TestBed.resetTestingModule())

  it('starts the inbox state when it is created', () => {
    render()

    expect(inbox.start).toHaveBeenCalledTimes(1)
  })

  describe('badge', () => {
    it('is hidden at zero, and the label carries no count', () => {
      render()

      expect(element().querySelector('.notification-bell__badge')).toBeNull()
      expect(button().getAttribute('aria-label')).toBe('Notifications')
    })

    it('shows the unread count, and says it in the label', () => {
      inbox.unreadCount.set(3)
      render()

      expect(element().querySelector('.notification-bell__badge')?.textContent?.trim()).toBe('3')
      expect(button().getAttribute('aria-label')).toBe('Notifications, 3 unread')
    })

    it('caps at 99+ in the badge, the label keeping the real count', () => {
      inbox.unreadCount.set(150)
      render()

      expect(element().querySelector('.notification-bell__badge')?.textContent?.trim()).toBe('99+')
      expect(button().getAttribute('aria-label')).toBe('Notifications, 150 unread')
    })
  })

  describe('panel', () => {
    it('opens a dialog on click, announced to assistive technologies', () => {
      render()
      expect(button().getAttribute('aria-haspopup')).toBe('dialog')
      expect(button().getAttribute('aria-expanded')).toBe('false')

      openPanel()

      expect(inbox.setOpen).toHaveBeenCalledWith(true)
      expect(element().querySelector('[role="dialog"]')?.getAttribute('aria-label')).toBe('Notifications')
      expect(button().getAttribute('aria-expanded')).toBe('true')
    })

    it('lists the entries with their wording, case and age, the unread one marked', () => {
      inbox.items.set([item('a'), item('b', { readAt: '2026-12-01T10:00:00Z' })])
      openPanel()

      const entries = element().querySelectorAll('.notification-bell__item')
      expect(entries).toHaveLength(2)
      expect(entries[0].textContent).toContain('Ada Lovelace added you to a case')
      // The case title is the header of the group, shown once for the entries of the case.
      expect(element().querySelector('.notification-bell__group-title')?.textContent).toContain('Quarterly plan')
      expect(entries[0].textContent).not.toContain('by Ada Lovelace')
      expect(entries[0].textContent).toContain('5 min ago')
      expect(entries[0].classList).toContain('notification-bell__item--unread')
      expect(entries[0].textContent).toContain('(unread)')
      expect(entries[1].classList).not.toContain('notification-bell__item--unread')
    })

    it('words an entry like the Companion card: the agent in the title, the question as the detail', () => {
      inbox.items.set([
        item('a', {
          typeId: 'agent.finished',
          title: 'Agent finished',
          variables: { caseTitle: 'Quarterly plan', namespaceId, agentName: 'Archay' },
        }),
        item('b', {
          typeId: 'agent.question',
          title: 'An agent asks you a question',
          variables: { caseTitle: 'Quarterly plan', namespaceId, agentName: 'Archay', question: 'Which branch?' },
        }),
      ])
      openPanel()

      const entries = element().querySelectorAll('.notification-bell__item')
      expect(entries[0].textContent).toContain('Archay finished')
      expect(entries[0].textContent).not.toContain('Agent finished')
      expect(entries[0].querySelector('.notification-bell__item-detail')).toBeNull()
      expect(entries[1].textContent).toContain('Archay asks')
      expect(entries[1].querySelector('.notification-bell__item-detail')?.textContent).toContain('Which branch?')
    })

    it('shows the title of the server, with no detail, for a type the client does not know', () => {
      inbox.items.set([item('a', { typeId: 'plugin.report', title: 'Report ready' })])
      openPanel()

      const entry = element().querySelector('.notification-bell__item') as HTMLElement
      expect(entry.textContent).toContain('Report ready')
      expect(entry.querySelector('.notification-bell__item-detail')).toBeNull()
    })

    it('keeps the kind of an entry whose case can no longer be read, with the fallback names', () => {
      inbox.items.set([
        item('a', { typeId: 'agent.finished', title: 'Agent finished', entity: undefined, variables: {} }),
      ])
      openPanel()

      const entry = element().querySelector('.notification-bell__item') as HTMLElement
      expect(entry.textContent).toContain('The agent finished')
      expect(entry.querySelector('.notification-bell__item-detail')).toBeNull()
    })

    it('says an entry is resolved once the action it asked for was done, and not before', () => {
      inbox.items.set([
        item('a', {
          typeId: 'agent.question',
          title: 'An agent asks you a question',
          resolvedAt: '2026-12-02T10:05:00Z',
        }),
        item('b', { typeId: 'agent.question', title: 'An agent asks you a question' }),
      ])
      openPanel()

      const entries = element().querySelectorAll('.notification-bell__item')
      expect(entries[0].textContent).toContain('Resolved')
      expect(entries[1].textContent).not.toContain('Resolved')
    })

    it('says there is nothing when the inbox is empty', () => {
      openPanel()

      expect(element().textContent).toContain('No notifications.')
    })

    it('closes on Escape and gives the focus back to the bell', () => {
      openPanel()

      document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))
      render()

      expect(inbox.setOpen).toHaveBeenLastCalledWith(false)
      expect(element().querySelector('[role="dialog"]')).toBeNull()
      expect(document.activeElement).toBe(button())
    })

    it('with several bells mounted, Escape closes the open one and focuses its own button', () => {
      // The case shell mounts a hidden bell (mobile topbar) before the visible one (sidebar).
      const hidden = fixture
      const visible = TestBed.createComponent(NotificationBellComponent)
      hidden.detectChanges()
      visible.detectChanges()
      const visibleElement = visible.nativeElement as HTMLElement
      const visibleButton = visibleElement.querySelector('.notification-bell__button') as HTMLButtonElement

      visibleButton.click()
      visible.detectChanges()
      hidden.detectChanges()
      expect(visibleElement.querySelector('[role="dialog"]')).not.toBeNull()
      expect((hidden.nativeElement as HTMLElement).querySelector('[role="dialog"]')).toBeNull()

      document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))
      visible.detectChanges()
      hidden.detectChanges()

      expect(visibleElement.querySelector('[role="dialog"]')).toBeNull()
      expect(inbox.setOpen).toHaveBeenCalledTimes(2)
      expect(inbox.setOpen).toHaveBeenLastCalledWith(false)
      expect(document.activeElement).toBe(visibleButton)
    })

    it('releases the shared open flag when an open bell is destroyed', () => {
      openPanel()

      fixture.destroy()

      expect(inbox.setOpen).toHaveBeenLastCalledWith(false)
    })

    it('closes on a click outside', () => {
      openPanel()
      ;(element().querySelector('.notification-bell__backdrop') as HTMLElement).click()
      render()

      expect(element().querySelector('[role="dialog"]')).toBeNull()
    })

    it('closes when the bell is clicked again', () => {
      openPanel()

      button().click()
      render()

      expect(element().querySelector('[role="dialog"]')).toBeNull()
    })

    it('offers more entries only when there are more, and asks for them', () => {
      inbox.items.set([item('a')])
      openPanel()
      expect(element().querySelector('.notification-bell__more')).toBeNull()

      inbox.hasMore.set(true)
      render()
      ;(element().querySelector('.notification-bell__more') as HTMLButtonElement).click()

      expect(inbox.loadMore).toHaveBeenCalledTimes(1)
    })

    it('links to the notification preferences', () => {
      openPanel()

      const link = element().querySelector('.notification-bell__footer a') as HTMLAnchorElement

      expect(link.textContent).toContain('Notification preferences')
      expect(link.getAttribute('href')).toBe('/user')
    })
  })

  describe('an entry', () => {
    it('marks a member notification (case.added) read and opens its case on click', () => {
      inbox.items.set([item('a', { typeId: 'case.added' })])
      openPanel()
      ;(element().querySelector('.notification-bell__item') as HTMLButtonElement).click()
      render()

      expect(inbox.markRead).toHaveBeenCalledWith('a')
      expect(navigate).toHaveBeenCalledWith(['/home'], { queryParams: { ns: namespaceId, case: caseId } })
      expect(element().querySelector('[role="dialog"]')).toBeNull()
    })

    it('opens its case in this tab even when another tab owns the namespace', () => {
      inbox.items.set([item('a')])
      openPanel()
      ;(element().querySelector('.notification-bell__item') as HTMLButtonElement).click()

      expect(navigate).toHaveBeenCalledWith(['/home'], { queryParams: { ns: namespaceId, case: caseId } })
      expect(tabCoordinator.broadcastNavigate).not.toHaveBeenCalled()
    })

    it('does not mark an entry already read again, but still opens its case', () => {
      inbox.items.set([item('a', { readAt: '2026-12-01T10:00:00Z' })])
      openPanel()
      ;(element().querySelector('.notification-bell__item') as HTMLButtonElement).click()

      expect(inbox.markRead).not.toHaveBeenCalled()
      expect(navigate).toHaveBeenCalledWith(['/home'], { queryParams: { ns: namespaceId, case: caseId } })
    })

    it('only marks read, and leaves the panel open, when it names no case the user can open', () => {
      inbox.items.set([item('a', { entity: undefined, variables: {} })])
      openPanel()
      ;(element().querySelector('.notification-bell__item') as HTMLButtonElement).click()
      render()

      expect(inbox.markRead).toHaveBeenCalledWith('a')
      expect(navigate).not.toHaveBeenCalled()
      expect(element().querySelector('[role="dialog"]')).not.toBeNull()
    })

    it('is a button, so that the keyboard operates it', () => {
      inbox.items.set([item('a')])
      openPanel()

      expect(element().querySelector('.notification-bell__item')?.tagName).toBe('BUTTON')
    })
  })

  describe('groups', () => {
    const subCaseItem = (id: string): NotificationItem =>
      item(id, {
        entity: { type: 'Case', id: 'sub-1' },
        variables: {
          caseTitle: 'Sub task',
          rootCaseId: caseId,
          rootCaseTitle: 'Quarterly plan',
          namespaceId,
        },
      })

    it('renders the entries of one case under one header, with the sub-case title on its own entry', () => {
      inbox.items.set([item('a'), subCaseItem('b')])
      openPanel()

      expect(element().querySelectorAll('.notification-bell__group')).toHaveLength(1)
      expect(element().querySelectorAll('.notification-bell__group-header')).toHaveLength(1)
      expect(element().querySelector('.notification-bell__group-title')?.textContent).toContain('Quarterly plan')
      const entries = element().querySelectorAll('.notification-bell__item')
      expect(entries).toHaveLength(2)
      expect(entries[0].textContent).not.toContain('Quarterly plan')
      expect(entries[1].textContent).toContain('Sub task')
    })

    it('opens the root case from the header, closes the panel and marks nothing read', () => {
      inbox.items.set([item('a')])
      openPanel()
      ;(element().querySelector('.notification-bell__group-open') as HTMLButtonElement).click()
      render()

      expect(navigate).toHaveBeenCalledWith(['/home'], { queryParams: { ns: namespaceId, case: caseId } })
      expect(inbox.markRead).not.toHaveBeenCalled()
      expect(element().querySelector('[role="dialog"]')).toBeNull()
    })

    it('opens the root case from the header in this tab even when another tab owns the namespace', () => {
      inbox.items.set([item('a')])
      openPanel()
      ;(element().querySelector('.notification-bell__group-open') as HTMLButtonElement).click()

      expect(navigate).toHaveBeenCalledWith(['/home'], { queryParams: { ns: namespaceId, case: caseId } })
      expect(tabCoordinator.broadcastNavigate).not.toHaveBeenCalled()
    })

    it('deletes one entry from its own button, without opening its case or marking it read', () => {
      inbox.items.set([item('a'), item('b')])
      openPanel()
      ;(element().querySelectorAll('.notification-bell__item-delete')[1] as HTMLButtonElement).click()

      expect(inbox.delete).toHaveBeenCalledWith(['b'])
      expect(navigate).not.toHaveBeenCalled()
      expect(inbox.markRead).not.toHaveBeenCalled()
    })

    it('deletes every entry of a group from the header', () => {
      inbox.items.set([item('a'), subCaseItem('b')])
      openPanel()
      ;(element().querySelector('.notification-bell__group-delete') as HTMLButtonElement).click()

      expect(inbox.delete).toHaveBeenCalledWith(['a', 'b'])
    })

    it('gives the delete buttons an accessible name', () => {
      inbox.items.set([item('a')])
      openPanel()

      expect(element().querySelector('.notification-bell__group-delete')?.getAttribute('aria-label')).toBe(
        'Delete the notifications of Quarterly plan'
      )
      expect(element().querySelector('.notification-bell__item-delete')?.getAttribute('aria-label')).toBe(
        'Delete notification Ada Lovelace added you to a case'
      )
    })

    it('shows an entry with no readable case alone, with no header', () => {
      inbox.items.set([item('a', { entity: undefined, variables: {} })])
      openPanel()

      expect(element().querySelector('.notification-bell__group-header')).toBeNull()
      expect(element().querySelectorAll('.notification-bell__item')).toHaveLength(1)
      expect(element().querySelectorAll('.notification-bell__item-delete')).toHaveLength(1)
    })

    it('never nests a button in a button', () => {
      inbox.items.set([item('a'), subCaseItem('b')])
      openPanel()

      expect(element().querySelectorAll('button button')).toHaveLength(0)
    })
  })

  describe('mark all as read', () => {
    it('is enabled with unread entries, and marks them all', () => {
      inbox.unreadCount.set(2)
      inbox.items.set([item('a'), item('b')])
      openPanel()
      const markAll = element().querySelector('.notification-bell__header button') as HTMLButtonElement

      expect(markAll.disabled).toBe(false)
      markAll.click()

      expect(inbox.markAllRead).toHaveBeenCalledTimes(1)
    })

    it('is disabled when nothing is unread', () => {
      inbox.items.set([item('a', { readAt: '2026-12-01T10:00:00Z' })])
      openPanel()

      expect((element().querySelector('.notification-bell__header button') as HTMLButtonElement).disabled).toBe(true)
    })
  })
})
