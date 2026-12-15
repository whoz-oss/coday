import { ComponentFixture, TestBed } from '@angular/core/testing'
import { signal } from '@angular/core'
import { Router } from '@angular/router'
import { CaseTitle, CaseTitleStateService } from '../../../services/case-title-state.service'
import { DelegationResult } from '../models/delegation.models'
import { DelegationResultComponent } from './delegation-result.component'

const ID = '0b6f3f5e-3c1a-4a43-9a6e-7d0c5b1f2a11'

describe('DelegationResultComponent', () => {
  let fixture: ComponentFixture<DelegationResultComponent>
  let navigateByUrl: jest.Mock

  /** Lets the observer and the effects of the directive settle. */
  async function settle(): Promise<void> {
    fixture.detectChanges()
    await Promise.resolve()
    await new Promise((resolve) => setTimeout(resolve))
    fixture.detectChanges()
  }

  async function render(result: Partial<DelegationResult>): Promise<void> {
    fixture = TestBed.createComponent(DelegationResultComponent)
    fixture.componentRef.setInput('result', { delegationId: 'd-1', toolRequestId: 't-1', ...result })
    await settle()
  }

  const link = (): HTMLAnchorElement | null => fixture.nativeElement.querySelector('a[data-case-ref]')

  beforeEach(() => {
    navigateByUrl = jest.fn().mockResolvedValue(true)
    TestBed.configureTestingModule({
      providers: [
        { provide: Router, useValue: { navigateByUrl } },
        {
          provide: CaseTitleStateService,
          useValue: {
            titleOf: jest.fn(() => signal<CaseTitle>({ state: 'known', title: 'Billing migration' })),
          },
        },
      ],
    })
  })

  afterEach(() => TestBed.resetTestingModule())

  it('labels a case reference of the outcome with the title the reader may see', async () => {
    await render({ result: `See agentos://case/${ID} for the details` })

    expect(link()!.getAttribute('href')).toBe(`/home?case=${ID}`)
    // Without [agentosCaseRefs] on the host, the anchor would keep the placeholder `Case 0b6f3f5e`.
    expect(link()!.textContent).toBe('Billing migration')
  })

  it('opens the case on a plain click, in the app, and leaves a click with a modifier to the browser', async () => {
    await render({ result: `See agentos://case/${ID}` })
    const plain = new MouseEvent('click', { bubbles: true, cancelable: true, button: 0 })
    link()!.dispatchEvent(plain)

    expect(plain.defaultPrevented).toBe(true)
    expect(navigateByUrl).toHaveBeenCalledWith(`/home?case=${ID}`)

    navigateByUrl.mockClear()
    const ctrl = new MouseEvent('click', { bubbles: true, cancelable: true, button: 0, ctrlKey: true })
    link()!.dispatchEvent(ctrl)

    expect(ctrl.defaultPrevented).toBe(false)
    expect(navigateByUrl).not.toHaveBeenCalled()
  })

  it('renders an outcome without a reference as it was, with no case link', async () => {
    await render({ result: 'Done, nothing to report.' })

    expect(link()).toBeNull()
    expect(fixture.nativeElement.textContent).toContain('Done, nothing to report.')
  })
})
