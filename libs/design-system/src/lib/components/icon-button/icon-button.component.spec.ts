import { ComponentFixture, TestBed } from '@angular/core/testing'
import { IconButtonComponent, IconButtonVariant } from './icon-button.component'

describe('IconButtonComponent', () => {
  let fixture: ComponentFixture<IconButtonComponent>

  function render(variant: IconButtonVariant): void {
    fixture = TestBed.createComponent(IconButtonComponent)
    fixture.componentRef.setInput('icon', 'mic')
    fixture.componentRef.setInput('title', 'Record')
    fixture.componentRef.setInput('variant', variant)
    fixture.detectChanges()
  }

  const button = (): HTMLButtonElement => (fixture.nativeElement as HTMLElement).querySelector('button')!
  const icon = (): HTMLElement => button().querySelector('mat-icon')!

  beforeEach(() => {
    TestBed.configureTestingModule({ imports: [IconButtonComponent] })
  })

  it.each<IconButtonVariant>(['neutral', 'filled'])(
    'the %s variant is round and uses the outlined icon font',
    (variant) => {
      render(variant)
      expect(button().classList).toContain(`variant-${variant}`)
      expect(icon().classList).toContain('material-icons-outlined')
      expect((fixture.nativeElement as HTMLElement).classList).toContain('ds-icon-button--round')
    }
  )

  it.each<IconButtonVariant>(['default', 'primary', 'danger'])(
    'the %s variant keeps the default icon font and no round host class',
    (variant) => {
      render(variant)
      expect(button().classList).toContain(`variant-${variant}`)
      expect(icon().classList).not.toContain('material-icons-outlined')
      expect((fixture.nativeElement as HTMLElement).classList).not.toContain('ds-icon-button--round')
    }
  )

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
