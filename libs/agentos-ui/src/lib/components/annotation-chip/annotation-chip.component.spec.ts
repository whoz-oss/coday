import { ComponentFixture, TestBed } from '@angular/core/testing'
import { AnnotationChipComponent } from './annotation-chip.component'

describe('AnnotationChipComponent', () => {
  let fixture: ComponentFixture<AnnotationChipComponent>

  beforeEach(() => {
    fixture = TestBed.createComponent(AnnotationChipComponent)
    fixture.componentRef.setInput('quote', 'The second step of the plan,\nwhich runs the migration first')
    fixture.componentRef.setInput('comment', 'Why before the backup?')
    fixture.detectChanges()
  })

  const el = (): HTMLElement => fixture.nativeElement

  it('shows the start of the passage and the comment, the whole of both in its title', () => {
    expect(el().querySelector('.annotation-chip__quote')?.textContent?.trim()).toBe(
      '“The second step of the plan, which runs…”'
    )
    expect(el().querySelector('.annotation-chip__comment')?.textContent?.trim()).toBe('Why before the backup?')
    expect(el().querySelector('.annotation-chip__open')?.getAttribute('title')).toBe(
      '“The second step of the plan, which runs the migration first”\nWhy before the backup?'
    )
  })

  it('asks to show the passage when pressed, and to remove the comment with its cross', () => {
    const events: string[] = []
    fixture.componentInstance.opened.subscribe(() => events.push('opened'))
    fixture.componentInstance.removed.subscribe(() => events.push('removed'))
    ;(el().querySelector('.annotation-chip__open') as HTMLButtonElement).click()
    ;(el().querySelector('ds-icon-button button') as HTMLButtonElement).click()

    expect(events).toEqual(['opened', 'removed'])
  })
})
