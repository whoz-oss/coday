import { Component, inject, signal } from '@angular/core'
import { ComponentFixture, TestBed } from '@angular/core/testing'
import { DomSanitizer, SafeHtml } from '@angular/platform-browser'
import { Router } from '@angular/router'
import { AgentosCaseRefsDirective } from './agentos-case-refs.directive'
import { CaseTitle, CaseTitleStateService } from '../../services/case-title-state.service'

const ID = '0b6f3f5e-3c1a-4a43-9a6e-7d0c5b1f2a11'
const OTHER = '9c1d2e3f-4a5b-4c6d-8e7f-a1b2c3d4e5f6'

function anchor(id: string, label: 'auto' | 'own', text: string): string {
  return (
    `<a href="/home?case=${id}" class="agentos-case-ref" data-case-ref="${id}" data-case-label="${label}" ` +
    `title="agentos://case/${id}">${text}</a>`
  )
}

@Component({
  standalone: true,
  imports: [AgentosCaseRefsDirective],
  template: `<div id="host" [agentosCaseRefs]="enabled()" [innerHTML]="html()"></div>`,
})
class HostComponent {
  private readonly sanitizer = inject(DomSanitizer)
  readonly enabled = signal(true)
  /** Trusted like the markdown service does (its output is sanitized by DOMPurify): Angular would drop data-*. */
  readonly html = signal<SafeHtml>('')
  setHtml(markup: string): void {
    this.html.set(this.sanitizer.bypassSecurityTrustHtml(markup))
  }
}

describe('AgentosCaseRefsDirective', () => {
  let fixture: ComponentFixture<HostComponent>
  let titles: Record<string, ReturnType<typeof signal<CaseTitle>>>
  let navigateByUrl: jest.Mock

  const host = (): HTMLElement => fixture.nativeElement.querySelector('#host')
  const link = (): HTMLAnchorElement => host().querySelector('a') as HTMLAnchorElement

  /** Lets the observer and the effects settle. */
  async function settle(): Promise<void> {
    fixture.detectChanges()
    await Promise.resolve()
    await new Promise((resolve) => setTimeout(resolve))
    fixture.detectChanges()
  }

  async function render(html: string): Promise<void> {
    fixture.componentInstance.setHtml(html)
    await settle()
  }

  beforeEach(() => {
    titles = {
      [ID]: signal<CaseTitle>({ state: 'known', title: 'Billing migration' }),
      [OTHER]: signal<CaseTitle>({ state: 'unavailable' }),
    }
    navigateByUrl = jest.fn().mockResolvedValue(true)
    TestBed.configureTestingModule({
      providers: [
        { provide: Router, useValue: { navigateByUrl } },
        { provide: CaseTitleStateService, useValue: { titleOf: (id: string) => titles[id] } },
      ],
    })
    fixture = TestBed.createComponent(HostComponent)
    fixture.detectChanges()
  })

  afterEach(() => TestBed.resetTestingModule())

  it('labels a bare reference with the title the reader may see, through textContent', async () => {
    await render(anchor(ID, 'auto', 'Case 0b6f3f5e'))

    expect(link().textContent).toBe('Billing migration')
    expect(link().classList.contains('agentos-case-ref--unavailable')).toBe(false)
  })

  it('never takes a title for HTML', async () => {
    titles[ID].set({ state: 'known', title: '<b>bold</b><img src=x onerror=alert(1)>' })
    await render(anchor(ID, 'auto', 'Case 0b6f3f5e'))

    expect(link().querySelector('b, img')).toBeNull()
    expect(link().textContent).toBe('<b>bold</b><img src=x onerror=alert(1)>')
  })

  it('keeps the placeholder of a case that is not available, dimmed, with its tooltip', async () => {
    await render(anchor(OTHER, 'auto', 'Case 9c1d2e3f'))

    expect(link().textContent).toBe('Case 9c1d2e3f')
    expect(link().classList.contains('agentos-case-ref--unavailable')).toBe(true)
    expect(link().getAttribute('title')).toBe('Case not available')
  })

  it('keeps the placeholder while the title is pending', async () => {
    titles[ID].set({ state: 'pending' })
    await render(anchor(ID, 'auto', 'Case 0b6f3f5e'))

    expect(link().textContent).toBe('Case 0b6f3f5e')
    expect(link().classList.contains('agentos-case-ref--unavailable')).toBe(true)
  })

  it('keeps the own label of a markdown link and gives the title as its tooltip', async () => {
    await render(anchor(ID, 'own', 'the billing case'))

    expect(link().textContent).toBe('the billing case')
    expect(link().getAttribute('title')).toBe('Billing migration')
  })

  it('follows a change of the title', async () => {
    await render(anchor(ID, 'auto', 'Case 0b6f3f5e'))

    titles[ID].set({ state: 'known', title: 'Renamed' })
    await settle()

    expect(link().textContent).toBe('Renamed')
  })

  it('labels the anchors again when the host is rendered again, as streaming does on every chunk', async () => {
    await render(anchor(ID, 'auto', 'Case 0b6f3f5e'))
    expect(link().textContent).toBe('Billing migration')

    await render(`<p>more text</p>${anchor(ID, 'auto', 'Case 0b6f3f5e')}`)

    expect(link().textContent).toBe('Billing migration')
  })

  it('turns a plain click into a navigation and prevents the default', async () => {
    await render(anchor(ID, 'auto', 'Case 0b6f3f5e'))
    const event = new MouseEvent('click', { bubbles: true, cancelable: true, button: 0 })

    link().dispatchEvent(event)

    expect(event.defaultPrevented).toBe(true)
    expect(navigateByUrl).toHaveBeenCalledWith(`/home?case=${ID}`)
  })

  it.each([{ ctrlKey: true }, { metaKey: true }, { shiftKey: true }, { button: 1 }])(
    'leaves a click with a modifier (%j) to the browser',
    async (init) => {
      await render(anchor(ID, 'auto', 'Case 0b6f3f5e'))
      const event = new MouseEvent('click', { bubbles: true, cancelable: true, ...init })

      link().dispatchEvent(event)

      expect(event.defaultPrevented).toBe(false)
      expect(navigateByUrl).not.toHaveBeenCalled()
    }
  )

  it('leaves the other links alone', async () => {
    await render('<a href="https://example.org">docs</a>')
    const event = new MouseEvent('click', { bubbles: true, cancelable: true, button: 0 })

    link().dispatchEvent(event)

    expect(event.defaultPrevented).toBe(false)
    expect(navigateByUrl).not.toHaveBeenCalled()
  })

  describe('turned off (the exchange viewer edits its document in place)', () => {
    it('labels nothing, and navigates nowhere', async () => {
      fixture.componentInstance.enabled.set(false)
      await render(anchor(ID, 'auto', 'Case 0b6f3f5e'))
      const event = new MouseEvent('click', { bubbles: true, cancelable: true, button: 0 })

      link().dispatchEvent(event)

      expect(link().textContent).toBe('Case 0b6f3f5e')
      expect(event.defaultPrevented).toBe(false)
      expect(navigateByUrl).not.toHaveBeenCalled()
    })

    it('puts back the placeholder label, the reference as tooltip and no dimming when it turns off', async () => {
      await render(anchor(ID, 'auto', 'Case 0b6f3f5e') + anchor(OTHER, 'own', 'my label'))
      expect(host().querySelectorAll('a')[0].textContent).toBe('Billing migration')

      fixture.componentInstance.enabled.set(false)
      await settle()

      const [first, second] = Array.from(host().querySelectorAll('a'))
      expect(first.textContent).toBe('Case 0b6f3f5e')
      expect(first.getAttribute('title')).toBe(`agentos://case/${ID}`)
      expect(second.textContent).toBe('my label')
      expect(second.getAttribute('title')).toBe(`agentos://case/${OTHER}`)
      expect(second.classList.contains('agentos-case-ref--unavailable')).toBe(false)
    })

    it('labels again when it turns back on', async () => {
      fixture.componentInstance.enabled.set(false)
      await render(anchor(ID, 'auto', 'Case 0b6f3f5e'))

      fixture.componentInstance.enabled.set(true)
      await settle()

      expect(link().textContent).toBe('Billing migration')
    })
  })
})
