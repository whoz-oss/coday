import { signal } from '@angular/core'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { NotificationCatalog, NotificationCategoryPolicyEnum } from '@whoz-oss/agentos-api-client'
import { NotificationPreferencesStateService } from '../../services/notification-preferences-state.service'
import { NotificationPreferencesComponent } from './notification-preferences.component'

describe('NotificationPreferencesComponent', () => {
  let fixture: ComponentFixture<NotificationPreferencesComponent>
  let state: {
    catalog: ReturnType<typeof signal<NotificationCatalog | null>>
    loading: ReturnType<typeof signal<boolean>>
    error: ReturnType<typeof signal<string | null>>
    load: jest.Mock
    toggle: jest.Mock
  }

  const inApp = { id: 'in-app', title: 'In the app', description: 'd' }
  const email = { id: 'email', title: 'E-mail', description: 'd' }

  const cell = (channelId: string, enabled: boolean, defaultEnabled = enabled) => ({
    channelId,
    enabled,
    defaultEnabled,
    overridden: enabled !== defaultEnabled,
  })

  /**
   * One category the code of this screen has never heard of, next to another: the screen must render both from the
   * catalog alone, which is how a type added on the server shows up with no change here.
   */
  const catalog = (): NotificationCatalog => ({
    channels: [inApp, email],
    categories: [
      {
        id: 'shared-cases',
        title: 'Shared cases',
        description: 'Cases other people share with you.',
        policy: NotificationCategoryPolicyEnum.OPT_OUT,
        types: [
          {
            id: 'case.added',
            title: 'Added to a case',
            description: 'Someone added you to a case.',
            channels: [cell('in-app', true), cell('email', true)],
          },
        ],
      },
      {
        id: 'quarterly-reports',
        title: 'Quarterly reports',
        description: 'Reports we generate.',
        subgroup: 'Finance',
        policy: NotificationCategoryPolicyEnum.OPT_IN,
        types: [
          {
            id: 'report.ready',
            title: 'Report ready',
            description: 'A report you asked for is ready.',
            channels: [cell('in-app', false)],
          },
        ],
      },
    ],
  })

  const element = (): HTMLElement => fixture.nativeElement as HTMLElement
  const switches = (): HTMLInputElement[] => Array.from(element().querySelectorAll('input[type="checkbox"]'))
  const switchLabelled = (label: string): HTMLInputElement | undefined =>
    switches().find((input) => input.getAttribute('aria-label') === label)

  function render(value: NotificationCatalog | null = catalog()): void {
    state.catalog.set(value)
    fixture.detectChanges()
  }

  beforeEach(() => {
    state = {
      catalog: signal<NotificationCatalog | null>(null),
      loading: signal(false),
      error: signal<string | null>(null),
      load: jest.fn(),
      toggle: jest.fn(),
    }
    TestBed.configureTestingModule({
      imports: [NotificationPreferencesComponent],
      providers: [{ provide: NotificationPreferencesStateService, useValue: state }],
    })
    fixture = TestBed.createComponent(NotificationPreferencesComponent)
  })

  afterEach(() => TestBed.resetTestingModule())

  it('is a section to embed: it draws no page frame and no page header', () => {
    render()

    expect(element().querySelector('ds-page')).toBeNull()
    expect(element().querySelector('ds-section-header')).toBeNull()
  })

  it('loads the catalog when it opens', () => {
    render(null)

    expect(state.load).toHaveBeenCalledTimes(1)
  })

  it('renders every category, type and channel of the catalog, none of them known to the code', () => {
    render()

    const text = element().textContent ?? ''
    expect(text).toContain('Shared cases')
    expect(text).toContain('Added to a case')
    expect(text).toContain('Someone added you to a case.')
    // A category and a type that exist only in this fake catalog.
    expect(text).toContain('Quarterly reports')
    expect(text).toContain('Finance')
    expect(text).toContain('Report ready')
    expect(Array.from(element().querySelectorAll('th')).map((th) => th.textContent?.trim())).toEqual(
      expect.arrayContaining(['In the app', 'E-mail'])
    )
  })

  it('puts the definition of a category on the heading line, and says nothing of the default policy', () => {
    render()

    const text = element().textContent ?? ''
    expect(text).toContain('Shared cases: cases other people share with you')
    expect(text).toContain('Quarterly reports: reports we generate')
    expect(text).not.toContain('You receive these by default')
    expect(text).not.toContain('Turn on only what you need.')
    expect(text).not.toContain('Defaults differ by channel.')
  })

  it('keeps the capitals of an acronym at the start of a definition', () => {
    const acronym = catalog()
    acronym.categories[0].description = 'API calls made for you.'

    render(acronym)

    expect(element().textContent).toContain('Shared cases: API calls made for you')
  })

  it('draws a switch only where the type offers the channel, reflecting what applies', () => {
    render()

    expect(switchLabelled('Added to a case \u2014 In the app')?.checked).toBe(true)
    expect(switchLabelled('Added to a case \u2014 E-mail')?.checked).toBe(true)
    expect(switchLabelled('Report ready \u2014 In the app')?.checked).toBe(false)
    // The report type has no e-mail: no switch, an empty cell.
    expect(switchLabelled('Report ready \u2014 E-mail')).toBeUndefined()
    expect(switches()).toHaveLength(3)
  })

  it('every switch has a role and a name of its own', () => {
    render()

    for (const input of switches()) {
      expect(input.getAttribute('role')).toBe('switch')
      expect(input.getAttribute('aria-label')).toBeTruthy()
    }
  })

  it('has one column per channel of the catalog, so none for a channel that is not offered', () => {
    const inAppOnly = catalog()
    inAppOnly.channels = [inApp]
    inAppOnly.categories[0].types[0].channels = [cell('in-app', true)]

    render(inAppOnly)

    expect(Array.from(element().querySelectorAll('th')).map((th) => th.textContent?.trim())).not.toContain('E-mail')
  })

  it('hands a toggle to the state with the new value', () => {
    render()

    const target = switchLabelled('Report ready \u2014 In the app') as HTMLInputElement
    target.checked = true
    target.dispatchEvent(new Event('change'))

    expect(state.toggle).toHaveBeenCalledWith('report.ready', 'in-app', true)
  })

  it('hands a toggle back to the default as the default value, for the state to drop the choice', () => {
    const overridden = catalog()
    overridden.categories[0].types[0].channels = [cell('in-app', false, true), cell('email', true)]
    render(overridden)

    const target = switchLabelled('Added to a case \u2014 In the app') as HTMLInputElement
    target.checked = true
    target.dispatchEvent(new Event('change'))

    expect(state.toggle).toHaveBeenCalledWith('case.added', 'in-app', true)
  })

  it('shows the error when a choice could not be saved', () => {
    state.error.set('Your choice could not be saved. Try again.')
    render()

    const notice = element().querySelector('ds-notice')
    expect(notice?.textContent).toContain('Your choice could not be saved. Try again.')
    expect(notice?.getAttribute('role')).toBe('alert')
  })

  it('shows no error notice when there is none', () => {
    render()

    expect(element().querySelector('ds-notice')).toBeNull()
  })

  it('says so when there is nothing to configure', () => {
    render({ channels: [], categories: [] })

    expect(element().textContent).toContain('There is nothing to configure yet.')
  })

  it('says it is loading before the catalog is there', () => {
    state.loading.set(true)
    render(null)

    expect(element().textContent).toContain('Loading')
  })
})
