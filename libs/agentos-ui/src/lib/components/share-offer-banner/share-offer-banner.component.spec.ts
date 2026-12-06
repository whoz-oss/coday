import { ComponentFixture, TestBed } from '@angular/core/testing'
import { ShareOfferBannerComponent } from './share-offer-banner.component'

describe('ShareOfferBannerComponent', () => {
  let fixture: ComponentFixture<ShareOfferBannerComponent>

  beforeEach(() => {
    TestBed.configureTestingModule({ imports: [ShareOfferBannerComponent] })
    fixture = TestBed.createComponent(ShareOfferBannerComponent)
    fixture.componentRef.setInput('namespaceName', 'Alpha')
    fixture.detectChanges()
  })

  const root = () => fixture.nativeElement as HTMLElement
  const button = (label: string) =>
    Array.from(root().querySelectorAll('button')).find((candidate) => candidate.textContent?.trim() === label)!

  it('names the namespace the case was created in', () => {
    expect(root().textContent?.replace(/\s+/g, ' ')).toContain('Share this case with people in Alpha?')
  })

  it('is an announced status region, not a dialog', () => {
    expect(root().querySelector('[role="status"]')).not.toBeNull()
    expect(root().querySelector('[role="dialog"]')).toBeNull()
    expect(root().querySelector('[aria-modal]')).toBeNull()
  })

  it('asks to share when Share... is clicked, and nothing else', () => {
    const shared = jest.fn()
    const dismissed = jest.fn()
    fixture.componentInstance.shareRequested.subscribe(shared)
    fixture.componentInstance.dismissed.subscribe(dismissed)

    button('Share...').click()

    expect(shared).toHaveBeenCalledTimes(1)
    expect(dismissed).not.toHaveBeenCalled()
  })

  it('is dismissed when Not now is clicked, and nothing else', () => {
    const shared = jest.fn()
    const dismissed = jest.fn()
    fixture.componentInstance.shareRequested.subscribe(shared)
    fixture.componentInstance.dismissed.subscribe(dismissed)

    button('Not now').click()

    expect(dismissed).toHaveBeenCalledTimes(1)
    expect(shared).not.toHaveBeenCalled()
  })
})
