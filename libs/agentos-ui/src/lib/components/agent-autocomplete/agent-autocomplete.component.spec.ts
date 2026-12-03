import { ComponentFixture, TestBed } from '@angular/core/testing'
import { AgentConfig } from '@whoz-oss/agentos-api-client'
import { MemberMention } from '../composer-autocomplete/member-mention'
import { AgentAutocompleteComponent } from './agent-autocomplete.component'

const agent = (name: string, description?: string): AgentConfig => ({ id: name, name, description }) as AgentConfig
const person = (handle: string): MemberMention => ({
  id: `u-${handle}`,
  handle,
  label: handle.toUpperCase(),
  email: `${handle}@example.com`,
})

describe('AgentAutocompleteComponent', () => {
  let fixture: ComponentFixture<AgentAutocompleteComponent>
  let selected: AgentConfig[]
  let mentioned: MemberMention[]

  function render(agents: AgentConfig[], members: MemberMention[] = []): HTMLElement {
    fixture = TestBed.createComponent(AgentAutocompleteComponent)
    fixture.componentRef.setInput('agents', agents)
    fixture.componentRef.setInput('members', members)
    selected = []
    mentioned = []
    fixture.componentInstance.selected.subscribe((a) => selected.push(a))
    fixture.componentInstance.memberSelected.subscribe((m) => mentioned.push(m))
    fixture.detectChanges()
    return fixture.nativeElement as HTMLElement
  }

  const options = (host: HTMLElement): HTMLElement[] =>
    Array.from(host.querySelectorAll<HTMLElement>('[role="option"]'))
  const headings = (host: HTMLElement): HTMLElement[] =>
    Array.from(host.querySelectorAll<HTMLElement>('.agent-autocomplete__group-label'))
  const names = (host: HTMLElement): string[] =>
    options(host).map((option) => option.querySelector('.agent-autocomplete__name')!.textContent!.trim())
  const active = (host: HTMLElement): string[] =>
    options(host)
      .filter((option) => option.getAttribute('aria-selected') === 'true')
      .map((option) => option.querySelector('.agent-autocomplete__name')!.textContent!.trim())

  beforeAll(() => {
    // jsdom has no layout: scrolling the active entry into view is a no-op there.
    Element.prototype.scrollIntoView = jest.fn()
  })

  afterEach(() => TestBed.resetTestingModule())

  describe('with people to mention', () => {
    it('labels the two groups, People under a separator, and leaves the headings out of the options', () => {
      const host = render([agent('Archay'), agent('Bob')], [person('alice')])

      expect(headings(host).map((heading) => heading.textContent!.trim())).toEqual(['Agents', 'People'])
      expect(headings(host)[0]!.classList.contains('agent-autocomplete__group-label--separated')).toBe(false)
      expect(headings(host)[1]!.classList.contains('agent-autocomplete__group-label--separated')).toBe(true)
      expect(names(host)).toEqual(['@Archay', '@Bob', '@alice'])
      for (const heading of headings(host)) expect(heading.getAttribute('role')).toBe('presentation')
    })

    it('lists the agents then the people, each group under its heading', () => {
      const host = render([agent('Archay')], [person('alice')])

      const order = Array.from(host.querySelectorAll('li')).map((li) => li.textContent!.trim().split(/\s+/)[0])

      expect(order).toEqual(['Agents', '@Archay', 'People', '@alice'])
    })

    it('has no Agents heading, and no separator, when there is no agent', () => {
      const host = render([], [person('alice')])

      expect(headings(host).map((heading) => heading.textContent!.trim())).toEqual(['People'])
      expect(headings(host)[0]!.classList.contains('agent-autocomplete__group-label--separated')).toBe(false)
    })

    it('walks the agents then the people with the arrows, skipping the headings', () => {
      const host = render([agent('Archay'), agent('Bob')], [person('alice'), person('carl')])
      const component = fixture.componentInstance
      expect(active(host)).toEqual(['@Archay'])

      component.navigate('ArrowDown')
      component.navigate('ArrowDown')
      fixture.detectChanges()
      expect(active(host)).toEqual(['@alice'])

      component.navigate('ArrowDown')
      component.navigate('ArrowDown')
      fixture.detectChanges()
      // The end of the list: it stays on the last person.
      expect(active(host)).toEqual(['@carl'])

      component.navigate('ArrowUp')
      component.navigate('ArrowUp')
      fixture.detectChanges()
      expect(active(host)).toEqual(['@Bob'])
    })

    it('emits the person, not an agent, on Enter once the first person is reached', () => {
      render([agent('Archay')], [person('alice')])
      const component = fixture.componentInstance

      component.navigate('ArrowDown')
      component.navigate('Enter')

      expect(mentioned.map((m) => m.handle)).toEqual(['alice'])
      expect(selected).toEqual([])
    })

    it('emits the agent on Enter while the first agent is active', () => {
      render([agent('Archay')], [person('alice')])

      fixture.componentInstance.navigate('Enter')

      expect(selected.map((a) => a.name)).toEqual(['Archay'])
      expect(mentioned).toEqual([])
    })

    it('selects with a click on an option, and nothing happens on a click on a heading', () => {
      const host = render([agent('Archay')], [person('alice')])

      headings(host).forEach((heading) => heading.click())
      expect(selected).toEqual([])
      expect(mentioned).toEqual([])

      options(host)[1]!.click()
      expect(mentioned.map((m) => m.handle)).toEqual(['alice'])
    })
  })

  describe('without people', () => {
    it('lists the agents as before, with no heading', () => {
      const host = render([agent('Archay'), agent('Bob')])

      expect(headings(host)).toEqual([])
      expect(options(host)).toHaveLength(2)
    })

    it('selects the active agent on Enter and moves with the arrows', () => {
      const host = render([agent('Archay'), agent('Bob')])

      fixture.componentInstance.navigate('ArrowDown')
      fixture.detectChanges()
      expect(active(host)).toEqual(['@Bob'])

      fixture.componentInstance.navigate('Enter')
      expect(selected.map((a) => a.name)).toEqual(['Bob'])
    })
  })
})
