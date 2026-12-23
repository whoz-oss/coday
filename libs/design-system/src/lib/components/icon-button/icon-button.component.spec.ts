import { ApplicationInitStatus } from '@angular/core'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { provideDsIcons } from '../../icons/icons'
import { IconButtonComponent } from './icon-button.component'
import { IconButtonShape, IconButtonVariant } from './icon-button.directive'

describe('IconButtonComponent', () => {
  let fixture: ComponentFixture<IconButtonComponent>

  function render(variant: IconButtonVariant, iconFilled?: boolean, shape?: IconButtonShape): void {
    fixture = TestBed.createComponent(IconButtonComponent)
    fixture.componentRef.setInput('icon', 'mic')
    fixture.componentRef.setInput('title', 'Record')
    fixture.componentRef.setInput('variant', variant)
    if (iconFilled !== undefined) {
      fixture.componentRef.setInput('iconFilled', iconFilled)
    }
    if (shape !== undefined) {
      fixture.componentRef.setInput('shape', shape)
    }
    fixture.detectChanges()
  }

  const host = (): HTMLElement => fixture.nativeElement as HTMLElement
  const button = (): HTMLButtonElement => host().querySelector('button.ds-icon-button')!
  const icon = (): HTMLElement => button().querySelector('mat-icon')!
  /** The icon font classes of the mat-icon: only the registry default, never a font set of its own. */
  const fontClasses = (): string[] => Array.from(icon().classList).filter((c) => c.startsWith('material-'))

  beforeEach(async () => {
    TestBed.configureTestingModule({ imports: [IconButtonComponent], providers: [provideDsIcons()] })
    await TestBed.inject(ApplicationInitStatus).donePromise
  })

  it('renders a native icon button, never a Material icon button', () => {
    render('default')
    expect(button()).not.toBeNull()
    expect(host().querySelector('[mat-icon-button]')).toBeNull()
    expect(host().querySelector('.mat-mdc-icon-button')).toBeNull()
  })

  it('names the button with its title', () => {
    render('default')
    expect(button().getAttribute('aria-label')).toBe('Record')
    expect(button().title).toBe('Record')
  })

  it.each<IconButtonVariant>(['default', 'primary', 'danger', 'neutral', 'filled', 'outlined'])(
    'the %s variant renders with the app icon font only, no font set of its own',
    (variant) => {
      render(variant)
      expect(button().classList).toContain(`ds-icon-button--${variant}`)
      expect(fontClasses()).toEqual(['material-symbols-outlined'])
    }
  )

  it.each<IconButtonVariant>(['neutral', 'filled'])(
    'the %s variant is round when asked with shape="round"',
    (variant) => {
      render(variant, undefined, 'round')
      expect(button().classList).toContain('ds-icon-button--round')
      expect(host().classList).toContain('ds-icon-button--round')
    }
  )

  it.each<IconButtonVariant>(['default', 'primary', 'danger', 'neutral', 'filled'])(
    'the %s variant is not round by itself',
    (variant) => {
      render(variant)
      expect(button().classList).toContain('ds-icon-button--square')
      expect(host().classList).not.toContain('ds-icon-button--round')
    }
  )

  it('is a toggle when pressed is set', () => {
    render('default')
    expect(button().hasAttribute('aria-pressed')).toBe(false)
    fixture.componentRef.setInput('pressed', true)
    fixture.detectChanges()
    expect(button().getAttribute('aria-pressed')).toBe('true')
  })

  it('fills the glyph when iconFilled is true', () => {
    render('default', true)
    expect(icon().classList).toContain('ds-icon--filled')
  })

  it('does not fill the glyph by default', () => {
    render('default')
    expect(icon().classList).not.toContain('ds-icon--filled')
  })

  it('emits action on click', () => {
    render('neutral')
    const emitted: number[] = []
    fixture.componentInstance.action.subscribe(() => emitted.push(1))
    button().click()
    expect(emitted).toHaveLength(1)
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
