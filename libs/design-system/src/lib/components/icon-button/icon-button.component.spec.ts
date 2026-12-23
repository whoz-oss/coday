import { ApplicationInitStatus } from '@angular/core'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { provideDsIcons } from '../../icons/icons'
import { IconButtonComponent, IconButtonVariant } from './icon-button.component'

describe('IconButtonComponent', () => {
  let fixture: ComponentFixture<IconButtonComponent>

  function render(variant: IconButtonVariant, iconFilled?: boolean): void {
    fixture = TestBed.createComponent(IconButtonComponent)
    fixture.componentRef.setInput('icon', 'mic')
    fixture.componentRef.setInput('title', 'Record')
    fixture.componentRef.setInput('variant', variant)
    if (iconFilled !== undefined) {
      fixture.componentRef.setInput('iconFilled', iconFilled)
    }
    fixture.detectChanges()
  }

  const button = (): HTMLButtonElement => (fixture.nativeElement as HTMLElement).querySelector('button')!
  const icon = (): HTMLElement => button().querySelector('mat-icon')!
  /** The icon font classes of the mat-icon: only the registry default, never a font set of its own. */
  const fontClasses = (): string[] => Array.from(icon().classList).filter((c) => c.startsWith('material-'))

  beforeEach(async () => {
    TestBed.configureTestingModule({ imports: [IconButtonComponent], providers: [provideDsIcons()] })
    await TestBed.inject(ApplicationInitStatus).donePromise
  })

  it.each<IconButtonVariant>(['neutral', 'filled'])('the %s variant is round', (variant) => {
    render(variant)
    expect(button().classList).toContain(`variant-${variant}`)
    expect((fixture.nativeElement as HTMLElement).classList).toContain('ds-icon-button--round')
  })

  it.each<IconButtonVariant>(['default', 'primary', 'danger', 'neutral', 'filled'])(
    'the %s variant renders with the app icon font only, no font set of its own',
    (variant) => {
      render(variant)
      expect(button().classList).toContain(`variant-${variant}`)
      expect(fontClasses()).toEqual(['material-symbols-outlined'])
    }
  )

  it.each<IconButtonVariant>(['default', 'primary', 'danger'])('the %s variant has no round host class', (variant) => {
    render(variant)
    expect((fixture.nativeElement as HTMLElement).classList).not.toContain('ds-icon-button--round')
  })

  it('fills the glyph when iconFilled is true', () => {
    render('default', true)
    expect(icon().classList).toContain('ds-icon--filled')
  })

  it('does not fill the glyph by default', () => {
    render('default')
    expect(icon().classList).not.toContain('ds-icon--filled')
  })

  it('does not emit when disabled', () => {
    render('neutral')
    const emitted: number[] = []
    fixture.componentInstance.action.subscribe(() => emitted.push(1))
    fixture.componentRef.setInput('disabled', true)
    fixture.detectChanges()

    button().click()

    expect(emitted).toHaveLength(0)
  })
})
