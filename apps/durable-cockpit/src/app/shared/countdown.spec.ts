import { Component, signal } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { CountdownComponent, formatRemaining } from './countdown'

@Component({
  imports: [CountdownComponent],
  template: `<dc-countdown [at]="at()" />`,
})
class HostComponent {
  // A signal: the host is refreshed whatever its change detection strategy (a plain field is not, under OnPush).
  readonly at = signal<string | undefined>('2026-11-01T10:04:32Z')
}

describe('countdown', () => {
  it('formats m:ss, h:mm:ss from an hour, and due now once reached', () => {
    expect(formatRemaining(272_000)).toBe('4:32')
    expect(formatRemaining(5_000)).toBe('0:05')
    expect(formatRemaining(61_000)).toBe('1:01')
    expect(formatRemaining(3_600_000 + 65_000)).toBe('1:01:05')
    expect(formatRemaining(0)).toBe('due now')
    expect(formatRemaining(-3_000)).toBe('due now')
  })

  describe('component', () => {
    beforeEach(() => {
      jest.useFakeTimers()
      jest.setSystemTime(new Date('2026-11-01T10:00:00Z'))
    })
    afterEach(() => jest.useRealTimers())

    it('ticks every second down to due now, and shows nothing without date', () => {
      const fixture = TestBed.createComponent(HostComponent)
      fixture.detectChanges()
      const text = () => (fixture.nativeElement as HTMLElement).textContent?.trim()
      expect(text()).toBe('4:32')

      jest.advanceTimersByTime(2000)
      fixture.detectChanges()
      expect(text()).toBe('4:30')

      jest.advanceTimersByTime(300_000)
      fixture.detectChanges()
      expect(text()).toBe('due now')

      fixture.componentInstance.at.set(undefined)
      fixture.detectChanges()
      expect(text()).toBe('')
    })
  })
})
