import { ComponentFixture, TestBed } from '@angular/core/testing'
import { AgentConfig } from '@whoz-oss/agentos-api-client'
import { EveryoneMention, MemberMention } from '../composer-autocomplete/member-mention'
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

  function render(
    agents: AgentConfig[],
    members: MemberMention[] = [],
    everyone: EveryoneMention | null = null
  ): HTMLElement {
    fixture = TestBed.createComponent(AgentAutocompleteComponent)
    fixture.componentRef.setInput('agents', agents)
    fixture.componentRef.setInput('members', members)
    fixture.componentRef.setInput('everyone', everyone)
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
    Array.from(host.querySelectorAll<HTMLElement>('.ds-option-list__group'))
  const names = (host: HTMLElement): string[] =>
    options(host).map((option) => option.querySelector('.ds-option-list__label')!.textContent!.trim())
  /** The group headers and the option labels, in DOM order (an option is read by its label cell, not its whole text). */
  const order = (host: HTMLElement): string[] =>
    Array.from(host.querySelectorAll('li')).map((li) =>
      (li.querySelector('.ds-option-list__label') ?? li).textContent!.trim()
    )
  const active = (host: HTMLElement): string[] =>
    options(host)
      .filter((option) => option.classList.contains('ds-option-list__item--active'))
      .map((option) => option.querySelector('.ds-option-list__label')!.textContent!.trim())

  beforeAll(() => {
    // jsdom has no layout: scrolling the active entry into view is a no-op there.
    Element.prototype.scrollIntoView = jest.fn()
  })

  afterEach(() => TestBed.resetTestingModule())

  describe('with people to mention', () => {
    it('labels the two groups, People under a separator, and leaves the headings out of the options', () => {
      const host = render([agent('Archay'), agent('Bob')], [person('alice')])

      expect(headings(host).map((heading) => heading.textContent!.trim())).toEqual(['Agents', 'People'])
      expect(headings(host)[0]!.classList.contains('ds-option-list__group--separated')).toBe(false)
      expect(headings(host)[1]!.classList.contains('ds-option-list__group--separated')).toBe(true)
      expect(names(host)).toEqual(['@Archay', '@Bob', '@alice'])
      for (const heading of headings(host)) expect(heading.getAttribute('role')).toBe('presentation')
    })

    it('lists the agents then the people, each group under its heading', () => {
      const host = render([agent('Archay')], [person('alice')])

      expect(order(host)).toEqual(['Agents', '@Archay', 'People', '@alice'])
    })

    it('has no Agents heading, and no separator, when there is no agent', () => {
      const host = render([], [person('alice')])

      expect(headings(host).map((heading) => heading.textContent!.trim())).toEqual(['People'])
      expect(headings(host)[0]!.classList.contains('ds-option-list__group--separated')).toBe(false)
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

  describe('with the @all row', () => {
    const everyone = (n: number): EveryoneMention => ({
      people: Array.from({ length: n }, (_, i) => ({
        id: `u-${i}`,
        label: `Person ${i + 1}`,
        initials: `P${i + 1}`,
        avatarUrl: null,
      })),
    })

    it('is the first option of the People group, never under Agents', () => {
      const host = render([agent('Archay')], [person('alice')], everyone(3))

      expect(order(host)).toEqual(['Agents', '@Archay', 'People', '@all', '@alice'])
      expect(names(host)).toEqual(['@Archay', '@all', '@alice'])
    })

    it('describes who it notifies, with the avatar stack in the description cell', () => {
      const host = render([], [person('alice')], everyone(6))
      const row = options(host)[0]!

      const description = row.querySelector('.ds-option-list__description')!
      expect(description.textContent).toContain('All members (6)')
      expect(description.querySelector('ds-avatar-stack')).not.toBeNull()
      expect(row.querySelector('.ds-option-list__text')!.children).toHaveLength(2)
    })

    it('is an option with an accessible name listing the people, and none is chosen', () => {
      const host = render([], [person('alice')], everyone(6))
      const row = options(host)[0]!

      expect(row.getAttribute('role')).toBe('option')
      expect(row.getAttribute('aria-selected')).toBe('false')
      expect(row.getAttribute('aria-label')).toBe(
        'Mention all 6 members: Person 1, Person 2, Person 3, Person 4 and 2 others'
      )
    })

    it('is grouped under People even when no person matches', () => {
      const host = render([], [], everyone(3))

      expect(headings(host).map((heading) => heading.textContent!.trim())).toEqual(['People'])
      expect(names(host)).toEqual(['@all'])
    })

    it('walks the agents, then @all, then the people with the arrows', () => {
      const host = render([agent('Archay')], [person('alice')], everyone(3))
      const component = fixture.componentInstance
      expect(active(host)).toEqual(['@Archay'])

      component.navigate('ArrowDown')
      fixture.detectChanges()
      expect(active(host)).toEqual(['@all'])

      component.navigate('ArrowDown')
      fixture.detectChanges()
      expect(active(host)).toEqual(['@alice'])

      component.navigate('ArrowDown')
      fixture.detectChanges()
      expect(active(host)).toEqual(['@alice'])
    })

    it('emits memberSelected with the handle all on Enter', () => {
      render([agent('Archay')], [person('alice')], everyone(3))
      const component = fixture.componentInstance

      component.navigate('ArrowDown')
      component.navigate('Enter')

      expect(mentioned.map((m) => m.handle)).toEqual(['all'])
      expect(selected).toEqual([])
    })

    it('still emits the person on Enter once past the @all row', () => {
      render([agent('Archay')], [person('alice')], everyone(3))
      const component = fixture.componentInstance

      component.navigate('ArrowDown')
      component.navigate('ArrowDown')
      component.navigate('Enter')

      expect(mentioned.map((m) => m.handle)).toEqual(['alice'])
    })

    it('is the active option on Enter when it is alone', () => {
      render([], [], everyone(3))

      fixture.componentInstance.navigate('Enter')

      expect(mentioned.map((m) => m.handle)).toEqual(['all'])
    })

    it('emits memberSelected with the handle all on a click', () => {
      const host = render([], [person('alice')], everyone(3))

      options(host)[0]!.click()

      expect(mentioned.map((m) => m.handle)).toEqual(['all'])
    })

    it('follows the mouse with the same indices as the keyboard', () => {
      const host = render([agent('Archay')], [person('alice')], everyone(3))

      options(host)[2]!.dispatchEvent(new Event('mouseenter'))
      fixture.detectChanges()
      expect(active(host)).toEqual(['@alice'])

      options(host)[1]!.dispatchEvent(new Event('mouseenter'))
      fixture.detectChanges()
      expect(active(host)).toEqual(['@all'])
    })
  })
})
