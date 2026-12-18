import { Component } from '@angular/core'
import { TestBed } from '@angular/core/testing'
import { provideRouter, Router } from '@angular/router'
import { RouterTestingHarness } from '@angular/router/testing'
import { legacyAgentosPrefixRoute } from './app.routes'

@Component({ selector: 'app-dummy', template: '' })
class DummyComponent {}

describe('legacyAgentosPrefixRoute', () => {
  let answer: boolean
  let guard: jest.Mock
  let router: Router
  let harness: RouterTestingHarness

  beforeEach(async () => {
    answer = true
    guard = jest.fn(() => answer)
    TestBed.configureTestingModule({
      providers: [
        provideRouter([
          legacyAgentosPrefixRoute,
          {
            path: 'home',
            component: DummyComponent,
            canDeactivate: [guard],
            runGuardsAndResolvers: 'paramsOrQueryParamsChange',
          },
          { path: ':ns/edit', component: DummyComponent },
        ]),
      ],
    })
    router = TestBed.inject(Router)
    harness = await RouterTestingHarness.create()
    await harness.navigateByUrl('/home?ns=a&case=1')
    guard.mockClear()
  })

  it('asks the canDeactivate guard of the current page only once for a legacy URL', async () => {
    await harness.navigateByUrl('/agentos/home?ns=a&case=2')

    expect(guard).toHaveBeenCalledTimes(1)
    expect(router.url).toBe('/home?ns=a&case=2')
  })

  it('stays on the current page when the single confirmation is cancelled', async () => {
    answer = false

    await harness.navigateByUrl('/agentos/home?ns=a&case=2')

    expect(guard).toHaveBeenCalledTimes(1)
    expect(router.url).toBe('/home?ns=a&case=1')
  })

  it('strips the prefix and keeps path, query params and fragment', async () => {
    await harness.navigateByUrl('/agentos/ns-1/edit?tab=x#top')

    expect(router.url).toBe('/ns-1/edit?tab=x#top')
  })

  it('leaves a URL without the prefix untouched', async () => {
    await harness.navigateByUrl('/home?ns=b')

    expect(guard).toHaveBeenCalledTimes(1)
    expect(router.url).toBe('/home?ns=b')
  })
})
