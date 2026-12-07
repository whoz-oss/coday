import { signal } from '@angular/core'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import {
  NotificationAdminChannelStatusEnum,
  NotificationAdminConfiguration,
  NotificationConfigurationFieldError,
} from '@whoz-oss/agentos-api-client'
import { AdminNotificationsStateService } from '../../services/admin-notifications-state.service'
import { AdminNotificationsComponent } from './admin-notifications.component'

describe('AdminNotificationsComponent', () => {
  let fixture: ComponentFixture<AdminNotificationsComponent>
  let state: {
    configuration: ReturnType<typeof signal<NotificationAdminConfiguration | null>>
    loading: ReturnType<typeof signal<boolean>>
    error: ReturnType<typeof signal<string | null>>
    fieldErrors: ReturnType<typeof signal<Record<string, NotificationConfigurationFieldError[]>>>
    load: jest.Mock
    setChannelEnabled: jest.Mock
    saveChannelConfiguration: jest.Mock
    setTypeEnabled: jest.Mock
    setTypeDefault: jest.Mock
  }

  /** A channel and a type that the code of the screen has never heard of, next to the built-in ones. */
  const configuration = (): NotificationAdminConfiguration => ({
    channels: [
      {
        id: 'in-app',
        title: 'In the app',
        description: 'Shown in the bell.',
        enabled: true,
        status: NotificationAdminChannelStatusEnum.AVAILABLE,
        values: {},
        secrets: [],
      },
      {
        id: 'pigeon',
        title: 'Carrier pigeon',
        description: 'Birds.',
        enabled: true,
        status: NotificationAdminChannelStatusEnum.NOT_CONFIGURED,
        configurationSchema: {
          type: 'object',
          required: ['loft', 'token'],
          properties: {
            loft: { type: 'string', title: 'Loft' },
            token: { type: 'string', title: 'Ring token', writeOnly: true },
          },
        },
        values: { loft: 'north' },
        secrets: [{ field: 'token', configured: true }],
      },
    ],
    categories: [
      {
        id: 'shared-cases',
        title: 'Shared cases',
        description: 'Cases other people share with you.',
        types: [
          {
            id: 'case.added',
            title: 'Added to a case',
            description: 'Someone added you to a case.',
            enabled: true,
            channels: [
              { channelId: 'in-app', registered: true, available: true, catalogDefault: true, effectiveDefault: true },
              {
                channelId: 'pigeon',
                registered: true,
                available: false,
                catalogDefault: false,
                instanceDefault: true,
                effectiveDefault: true,
              },
            ],
          },
        ],
      },
      {
        id: 'quarterly',
        title: 'Quarterly reports',
        description: 'Reports.',
        subgroup: 'Finance',
        types: [
          {
            id: 'report.ready',
            title: 'Report ready',
            description: 'A report is ready.',
            enabled: false,
            channels: [
              {
                channelId: 'in-app',
                registered: true,
                available: true,
                catalogDefault: false,
                effectiveDefault: false,
              },
            ],
          },
        ],
      },
    ],
  })

  const element = (): HTMLElement => fixture.nativeElement as HTMLElement
  const byLabel = <T extends Element>(selector: string, label: string): T | undefined =>
    (Array.from(element().querySelectorAll(selector)) as T[]).find((node) => node.getAttribute('aria-label') === label)
  const channelCard = (id: string): HTMLElement => element().querySelector(`[data-channel="${id}"]`) as HTMLElement

  function render(value: NotificationAdminConfiguration | null = configuration()): void {
    state.configuration.set(value)
    fixture.detectChanges()
  }

  beforeEach(() => {
    state = {
      configuration: signal<NotificationAdminConfiguration | null>(null),
      loading: signal(false),
      error: signal<string | null>(null),
      fieldErrors: signal<Record<string, NotificationConfigurationFieldError[]>>({}),
      load: jest.fn(),
      setChannelEnabled: jest.fn(),
      saveChannelConfiguration: jest.fn(),
      setTypeEnabled: jest.fn(),
      setTypeDefault: jest.fn(),
    }
    TestBed.configureTestingModule({
      imports: [AdminNotificationsComponent],
      providers: [{ provide: AdminNotificationsStateService, useValue: state }],
    })
    fixture = TestBed.createComponent(AdminNotificationsComponent)
  })

  afterEach(() => TestBed.resetTestingModule())

  it('loads the configuration when it opens', () => {
    render(null)

    expect(state.load).toHaveBeenCalledTimes(1)
  })

  it('says it is loading before the configuration is there', () => {
    state.loading.set(true)
    render(null)

    expect(element().textContent).toContain('Loading')
  })

  it('renders every channel with its title and description, and no status badge', () => {
    render()

    expect(channelCard('in-app').textContent).toContain('In the app')
    expect(channelCard('in-app').textContent).toContain('Shown in the bell.')
    expect(channelCard('pigeon').textContent).toContain('Carrier pigeon')
    expect(channelCard('in-app').textContent).not.toContain('Available')
    expect(channelCard('pigeon').textContent).not.toContain('Not configured')
    expect(element().querySelector('ds-tag')).toBeNull()
  })

  it('says what a channel that cannot deliver means for users, and nothing for one that can', () => {
    render()

    expect(channelCard('pigeon').textContent).toContain(
      'Not sent and hidden from user preferences while not configured.'
    )
    expect(channelCard('in-app').textContent).not.toContain('Not sent and hidden')
  })

  it('says so when a channel is disabled or invalid', () => {
    const config = configuration()
    config.channels[0] = { ...config.channels[0], enabled: false, status: NotificationAdminChannelStatusEnum.DISABLED }
    config.channels[1] = { ...config.channels[1], status: NotificationAdminChannelStatusEnum.INVALID_CONFIGURATION }

    render(config)

    expect(channelCard('in-app').textContent).toContain('hidden from user preferences while disabled.')
    expect(channelCard('pigeon').textContent).toContain('hidden from user preferences while invalid.')
  })

  it('renders the generated form only for a channel that has a schema', () => {
    render()

    expect(channelCard('in-app').querySelector('ds-json-schema-form')).toBeNull()
    expect(channelCard('pigeon').querySelector('ds-json-schema-form')).not.toBeNull()
    expect(channelCard('in-app').textContent).not.toContain('Save configuration')
    expect(channelCard('pigeon').textContent).toContain('Save configuration')
  })

  it('starts a configured secret empty, says it is stored, and offers to clear it', () => {
    render()

    const card = channelCard('pigeon')
    const secret = card.querySelector('input[type="password"]') as HTMLInputElement
    expect(secret.value).toBe('')
    expect(card.textContent).toContain('Stored. Leave empty to keep it.')
    expect(card.textContent).toContain('Clear the stored Ring token')
    expect(channelCard('in-app').textContent).not.toContain('Clear the stored')
  })

  it('lists the field errors of a refused configuration with the title of the property', () => {
    state.fieldErrors.set({ pigeon: [{ field: 'loft', code: 'TOO_LONG', message: 'Must be at most 5 characters' }] })
    render()

    const notice = channelCard('pigeon').querySelector('ds-notice')
    expect(notice?.textContent).toContain('Loft: Must be at most 5 characters')
    expect(notice?.getAttribute('role')).toBe('alert')
  })

  it('hands a channel switch to the state', () => {
    render()

    const input = byLabel<HTMLInputElement>('input', 'Enable Carrier pigeon') as HTMLInputElement
    input.checked = false
    input.dispatchEvent(new Event('change'))

    expect(state.setChannelEnabled).toHaveBeenCalledWith('pigeon', false)
  })

  it('saves the configuration without the empty secret, then with a clear when asked', () => {
    render()
    const card = channelCard('pigeon')
    const save = Array.from(card.querySelectorAll('button')).find((b) => b.textContent?.includes('Save configuration'))

    save?.click()
    expect(state.saveChannelConfiguration).toHaveBeenLastCalledWith(
      'pigeon',
      { configuration: { loft: 'north' }, clearSecrets: [] },
      expect.any(Function)
    )

    const clear = Array.from(card.querySelectorAll('input[type="checkbox"]')).find((input) =>
      input.parentElement?.textContent?.includes('Clear the stored')
    ) as HTMLInputElement
    clear.checked = true
    clear.dispatchEvent(new Event('change'))
    save?.click()
    expect(state.saveChannelConfiguration).toHaveBeenLastCalledWith(
      'pigeon',
      { configuration: { loft: 'north' }, clearSecrets: ['token'] },
      expect.any(Function)
    )
  })

  it('keeps what was typed in a channel form when something else is saved, and rebuilds it when the channel itself changes', () => {
    render()
    const typeInto = (value: string): void => {
      const input = channelCard('pigeon').querySelector('input[type="text"]') as HTMLInputElement
      input.value = value
      input.dispatchEvent(new Event('input'))
      fixture.detectChanges()
    }
    const save = (): void => {
      Array.from(channelCard('pigeon').querySelectorAll('button'))
        .find((b) => b.textContent?.includes('Save configuration'))
        ?.click()
    }
    typeInto('south')

    // Another setting is saved: only a type differs, the channel is untouched.
    const other = configuration()
    other.categories[0].types[0] = { ...other.categories[0].types[0], enabled: false }
    state.configuration.set(other)
    fixture.detectChanges()

    expect((channelCard('pigeon').querySelector('input[type="text"]') as HTMLInputElement).value).toBe('south')
    save()
    expect(state.saveChannelConfiguration).toHaveBeenLastCalledWith(
      'pigeon',
      { configuration: { loft: 'south' }, clearSecrets: [] },
      expect.any(Function)
    )

    // The stored values of the channel change: its form is rebuilt from the server state.
    const saved = configuration()
    saved.channels[1] = { ...saved.channels[1], values: { loft: 'east' } }
    state.configuration.set(saved)
    fixture.detectChanges()

    expect((channelCard('pigeon').querySelector('input[type="text"]') as HTMLInputElement).value).toBe('east')
  })

  it('forgets a Clear box ticked before the form of the channel was rebuilt', () => {
    render()
    const clear = (): HTMLInputElement =>
      Array.from(channelCard('pigeon').querySelectorAll('input[type="checkbox"]')).find((input) =>
        input.parentElement?.textContent?.includes('Clear the stored')
      ) as HTMLInputElement
    clear().checked = true
    clear().dispatchEvent(new Event('change'))
    fixture.detectChanges()
    expect(clear().checked).toBe(true)

    const saved = configuration()
    saved.channels[1] = { ...saved.channels[1], values: { loft: 'east' } }
    state.configuration.set(saved)
    fixture.detectChanges()

    expect(clear().checked).toBe(false)
  })

  it('groups the types by category, with the optional subgroup', () => {
    render()

    const text = element().textContent ?? ''
    expect(text).toContain('Shared cases')
    expect(text).toContain('Added to a case')
    expect(text).toContain('Quarterly reports')
    expect(text).toContain('Finance')
    expect(text).toContain('Report ready')
  })

  it('has an enabled switch per type, handed to the state', () => {
    render()

    expect(byLabel<HTMLInputElement>('input', 'Enable Added to a case')?.checked).toBe(true)
    expect(byLabel<HTMLInputElement>('input', 'Enable Report ready')?.checked).toBe(false)
    const input = byLabel<HTMLInputElement>('input', 'Enable Report ready') as HTMLInputElement
    input.checked = true
    input.dispatchEvent(new Event('change'))

    expect(state.setTypeEnabled).toHaveBeenCalledWith('report.ready', true)
  })

  it('says a disabled type is hidden and not sent', () => {
    render()

    const row = byLabel('input', 'Enable Report ready')?.closest('tr') as HTMLElement
    expect(row.textContent).toContain('Hidden from user preferences and not sent while disabled.')
    expect((byLabel('input', 'Enable Added to a case')?.closest('tr') as HTMLElement).textContent).not.toContain(
      'Hidden from user preferences'
    )
  })

  it('has one default switch per channel a type allows, and an empty cell otherwise', () => {
    render()

    expect(byLabel('input', 'Default of Added to a case for In the app')).toBeDefined()
    expect(byLabel('input', 'Default of Added to a case for Carrier pigeon')).toBeDefined()
    expect(byLabel('input', 'Default of Report ready for In the app')).toBeDefined()
    // Report ready does not allow the pigeon: an empty cell, no switch.
    expect(byLabel('input', 'Default of Report ready for Carrier pigeon')).toBeUndefined()
    expect(element().querySelector('select')).toBeNull()
  })

  it('shows what applies to a user who made no choice: On with no instance default, the instance default otherwise', () => {
    render()

    const inApp = byLabel<HTMLInputElement>('input', 'Default of Added to a case for In the app')
    const pigeon = byLabel<HTMLInputElement>('input', 'Default of Added to a case for Carrier pigeon')
    const reports = byLabel<HTMLInputElement>('input', 'Default of Report ready for In the app')
    expect(inApp?.getAttribute('role')).toBe('switch')
    expect(inApp?.checked).toBe(true)
    expect(inApp?.closest('label')?.textContent).toContain('On')
    expect(pigeon?.checked).toBe(true)
    expect(pigeon?.closest('td')?.textContent).toContain('(channel unavailable)')
    expect(reports?.checked).toBe(false)
    expect(reports?.closest('label')?.textContent).toContain('Off')
  })

  it('hands an explicit default to the state when a switch is toggled: off, then on', () => {
    render()
    const input = byLabel<HTMLInputElement>('input', 'Default of Added to a case for In the app') as HTMLInputElement

    input.checked = false
    input.dispatchEvent(new Event('change'))
    expect(state.setTypeDefault).toHaveBeenLastCalledWith('case.added', 'in-app', false)

    input.checked = true
    input.dispatchEvent(new Event('change'))
    expect(state.setTypeDefault).toHaveBeenLastCalledWith('case.added', 'in-app', true)
  })

  it('gives every switch an accessible name', () => {
    render()

    const controls = Array.from(element().querySelectorAll('input[role="switch"]'))
    expect(controls.length).toBeGreaterThan(0)
    for (const control of controls) expect(control.getAttribute('aria-label')).toBeTruthy()
  })

  it('shows the error when a change could not be saved', () => {
    state.error.set('The notification settings could not be saved.')
    render()

    const notice = element().querySelector('ds-notice')
    expect(notice?.textContent).toContain('The notification settings could not be saved.')
    expect(notice?.getAttribute('role')).toBe('alert')
  })

  it('says so when there is nothing to configure', () => {
    render({ channels: [], categories: [] })

    expect(element().textContent).toContain('There is nothing to configure yet.')
  })
})
