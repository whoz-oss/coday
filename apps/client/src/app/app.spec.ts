import { TestBed } from '@angular/core/testing'
import { HttpClientTestingModule } from '@angular/common/http/testing'
import { NavigationEnd, NavigationError, NavigationStart, Router } from '@angular/router'
import { Subject } from 'rxjs'
import { App, isChunkLoadError } from './app'

describe('App', () => {
  beforeEach(async () => {
    await TestBed.configureTestingModule({
      imports: [App, HttpClientTestingModule],
    }).compileComponents()
  })

  it('should create the app', () => {
    const fixture = TestBed.createComponent(App)
    const app = fixture.componentInstance
    expect(app).toBeTruthy()
  })

  describe('never a blank page', () => {
    const setup = () => {
      const fixture = TestBed.createComponent(App)
      const events = TestBed.inject(Router).events as unknown as Subject<unknown>
      const text = () => (fixture.nativeElement as HTMLElement).textContent ?? ''
      return { fixture, events, text }
    }

    it('shows a loader before the first navigation and while one is pending (e.g. a guard waiting for AgentOS)', () => {
      const { fixture, events, text } = setup()
      fixture.detectChanges()
      expect(text()).toContain('Loading Coday')

      events.next(new NavigationStart(1, '/home'))
      events.next(new NavigationEnd(1, '/home', '/home'))
      fixture.detectChanges()
      expect(text()).not.toContain('Loading Coday')

      events.next(new NavigationStart(2, '/home'))
      fixture.detectChanges()
      expect(text()).toContain('Loading Coday')
    })

    it('shows an error with a reload button when a navigation fails', () => {
      const { fixture, events, text } = setup()
      events.next(new NavigationStart(1, '/home'))
      events.next(new NavigationError(1, '/home', new Error('boom')))
      fixture.detectChanges()
      expect(text()).toContain('could not load this page')
      expect((fixture.nativeElement as HTMLElement).querySelector('button')).not.toBeNull()
    })

    it('tells the user Coday has been updated, with a button to load it, when a lazy chunk no longer exists', () => {
      const { fixture, events, text } = setup()
      events.next(new NavigationStart(1, '/home'))
      events.next(new NavigationError(1, '/home', new Error('Failed to fetch dynamically imported module')))
      fixture.detectChanges()
      expect(text()).toContain('Coday has been updated')
      expect(text()).not.toContain('could not load this page')
      const button = (fixture.nativeElement as HTMLElement).querySelector('button')
      expect(button?.textContent).toContain('Load the new version')
    })
  })

  describe('isChunkLoadError', () => {
    it.each([
      'Failed to fetch dynamically imported module: https://x/chunk-ABC.js',
      'error loading dynamically imported module',
      'Importing a module script failed.',
      'Loading chunk 42 failed.',
    ])('recognises "%s"', (message) => {
      expect(isChunkLoadError(new Error(message))).toBe(true)
    })

    it('recognises an error named ChunkLoadError', () => {
      const error = new Error('whatever')
      error.name = 'ChunkLoadError'
      expect(isChunkLoadError(error)).toBe(true)
    })

    it('does not take other errors for a chunk error', () => {
      expect(isChunkLoadError(new Error('boom'))).toBe(false)
      expect(isChunkLoadError('Failed to fetch dynamically imported module')).toBe(false)
      expect(isChunkLoadError(null)).toBe(false)
    })
  })
})
