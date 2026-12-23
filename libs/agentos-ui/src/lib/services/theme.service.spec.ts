import { TestBed } from '@angular/core/testing'
import { DsThemeService } from '@whoz-oss/design-system'
import { THEME_PORT } from './theme.service'

describe('THEME_PORT', () => {
  beforeEach(() => {
    localStorage.clear()
    document.documentElement.removeAttribute('data-theme')
    Object.defineProperty(window, 'matchMedia', {
      configurable: true,
      writable: true,
      value: jest.fn().mockImplementation((query: string) => ({
        matches: false,
        media: query,
        addEventListener: jest.fn(),
        removeEventListener: jest.fn(),
      })),
    })
    TestBed.configureTestingModule({})
  })

  it('is the shared DsThemeService instance', () => {
    expect(TestBed.inject(THEME_PORT)).toBe(TestBed.inject(DsThemeService))
  })

  it('writes data-theme through setTheme', () => {
    const port = TestBed.inject(THEME_PORT)

    port.setTheme({ variant: 'terminal', mode: 'dark' })

    expect(port.theme()).toEqual({ variant: 'terminal', mode: 'dark' })
    expect(document.documentElement.getAttribute('data-theme')).toBe('terminal-dark')
    expect(localStorage.getItem('agentos.theme.variant')).toBe('terminal')
  })
})
