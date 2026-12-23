import { TestBed } from '@angular/core/testing'
import { ActivatedRoute, Router } from '@angular/router'
import { MemberItemRoleEnum, NamespaceMembershipControllerService, Prompt } from '@whoz-oss/agentos-api-client'
import { of } from 'rxjs'
import { NamespaceRoleStateService } from '../../services/namespace-role-state.service'
import { hasAtLeastRole } from '../namespace-settings-layout/namespace-settings-access'
import { PromptStateService } from '../../services/prompt-state.service'
import { UserStateService } from '../../services/user-state.service'
import { NamespacePromptsComponent } from './namespace-prompts.component'

describe('NamespacePromptsComponent', () => {
  const prompt = (name: string) => ({ id: `p-${name}`, name, content: [], parameters: [] }) as unknown as Prompt

  function configure(extra: unknown[]) {
    TestBed.configureTestingModule({
      imports: [NamespacePromptsComponent],
      providers: [
        { provide: ActivatedRoute, useValue: { snapshot: { params: { namespaceId: 'ns-1' } } } },
        { provide: Router, useValue: { navigate: jest.fn() } },
        {
          provide: PromptStateService,
          useValue: {
            listPlatform: () => of([prompt('shared')]),
            listByNamespace: () => of([prompt('mine')]),
            delete: jest.fn(),
          },
        },
        ...(extra as never[]),
      ],
    })
  }

  function render(role: MemberItemRoleEnum | null): HTMLElement {
    configure([
      {
        provide: NamespaceRoleStateService,
        useValue: { canMaintainNamespace$: () => of(hasAtLeastRole(role, MemberItemRoleEnum.MAINTAINER)) },
      },
    ])
    const fixture = TestBed.createComponent(NamespacePromptsComponent)
    fixture.detectChanges()
    return fixture.nativeElement
  }

  const button = (root: HTMLElement, label: string) =>
    Array.from(root.querySelectorAll('button')).find((b) => b.textContent?.trim() === label)

  it.each([MemberItemRoleEnum.ADMIN, MemberItemRoleEnum.MAINTAINER])('offers New, Edit and Delete to a %s', (role) => {
    const root = render(role)

    expect(button(root, 'New prompt')).toBeDefined()
    expect(button(root, 'Edit')).toBeDefined()
    expect(root.querySelector('agentos-row-delete-action')).not.toBeNull()
  })

  it('keeps the list but hides New, Edit and Delete from a Member', () => {
    const root = render(MemberItemRoleEnum.MEMBER)

    expect(root.textContent).toContain('mine')
    expect(button(root, 'New prompt')).toBeUndefined()
    expect(button(root, 'Edit')).toBeUndefined()
    expect(root.querySelector('agentos-row-delete-action')).toBeNull()
    expect(button(root, 'Inherited')).toBeDefined()
  })

  it.each([MemberItemRoleEnum.MEMBER, MemberItemRoleEnum.MAINTAINER, MemberItemRoleEnum.ADMIN])(
    'offers View on the namespace row and the platform row to a %s',
    (role) => {
      const root = render(role)
      const views = Array.from(root.querySelectorAll('button')).filter((b) => b.textContent?.trim() === 'View')

      expect(views.map((b) => b.getAttribute('aria-label'))).toEqual(['View shared', 'View mine'])
    }
  )

  it('opens the platform prompt under /admin and the namespace prompt under its namespace', () => {
    const root = render(MemberItemRoleEnum.MEMBER)
    const router = TestBed.inject(Router)
    const [platformView, namespaceView] = Array.from(root.querySelectorAll('button')).filter(
      (b) => b.textContent?.trim() === 'View'
    )

    platformView.click()
    namespaceView.click()

    expect(router.navigate).toHaveBeenNthCalledWith(1, ['/agentos', 'admin', 'prompts', 'p-shared', 'inspect'])
    expect(router.navigate).toHaveBeenNthCalledWith(2, ['/agentos', 'ns-1', 'prompts', 'p-mine', 'inspect'])
  })

  it('reads the final role (maintainer) on first render when the role cache is already warm', () => {
    const membership = {
      getMembersNamespaceMembership: jest
        .fn()
        .mockReturnValue(
          of([{ id: 'me', externalId: 'me', email: 'me@example.com', role: MemberItemRoleEnum.MAINTAINER }])
        ),
    }
    configure([{ provide: NamespaceMembershipControllerService, useValue: membership }])
    TestBed.inject(UserStateService).currentUser.set({
      id: 'me',
      externalId: 'me',
      email: 'me@example.com',
      isAdmin: false,
    })
    TestBed.inject(NamespaceRoleStateService).canMaintainNamespace$('ns-1').subscribe()
    TestBed.tick()

    const fixture = TestBed.createComponent(NamespacePromptsComponent)
    expect((fixture.componentInstance as unknown as { canMaintain: () => boolean }).canMaintain()).toBe(true)
    fixture.detectChanges()

    expect(button(fixture.nativeElement, 'New prompt')).toBeDefined()
    expect(membership.getMembersNamespaceMembership).toHaveBeenCalledTimes(1)
  })
})
