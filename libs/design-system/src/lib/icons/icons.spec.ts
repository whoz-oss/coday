import { ApplicationInitStatus, Component } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { MatIconModule } from '@angular/material/icon'
import { DS_ICON_FONT_SET_CLASS, provideDsIcons } from './icons'

@Component({
  selector: 'ds-icons-host',
  imports: [MatIconModule],
  template: `<mat-icon>home</mat-icon>`,
})
class HostComponent {}

describe('provideDsIcons', () => {
  beforeEach(async () => {
    TestBed.configureTestingModule({ providers: [provideDsIcons()] })
    await TestBed.inject(ApplicationInitStatus).donePromise
  })

  it('renders mat-icon with Material Symbols Outlined only', () => {
    const fixture = TestBed.createComponent(HostComponent)
    fixture.detectChanges()
    const icon = fixture.nativeElement.querySelector('mat-icon') as HTMLElement
    expect(DS_ICON_FONT_SET_CLASS).toBe('material-symbols-outlined')
    expect(icon.classList).toContain('material-symbols-outlined')
    expect(Array.from(icon.classList).filter((c) => c.startsWith('material-'))).toEqual(['material-symbols-outlined'])
  })
})
