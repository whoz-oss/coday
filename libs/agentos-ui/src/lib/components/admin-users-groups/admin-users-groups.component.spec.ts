import { TestBed } from '@angular/core/testing'
import { ActivatedRoute } from '@angular/router'
import { NamespaceControllerService, NamespaceListItem, NamespaceListItemRoleEnum } from '@whoz-oss/agentos-api-client'
import { of } from 'rxjs'
import { AdminUsersGroupsComponent } from './admin-users-groups.component'

describe('AdminUsersGroupsComponent', () => {
  const namespace = (id: string, role: NamespaceListItemRoleEnum): NamespaceListItem =>
    ({ id, name: id, role, favorite: false, personal: false }) as NamespaceListItem

  function render(namespaces: NamespaceListItem[], query: Record<string, string> = {}) {
    TestBed.configureTestingModule({
      imports: [AdminUsersGroupsComponent],
      providers: [
        {
          provide: ActivatedRoute,
          useValue: { snapshot: { queryParamMap: { get: (key: string) => query[key] ?? null } } },
        },
        { provide: NamespaceControllerService, useValue: { listAllNamespace: () => of(namespaces) } },
      ],
    })
    const component = TestBed.createComponent(AdminUsersGroupsComponent).componentInstance as unknown as {
      namespaces: () => NamespaceListItem[]
      groupsNamespaceId: () => string | null
    }
    return component
  }

  const R = NamespaceListItemRoleEnum

  it('keeps only the namespaces the caller administers: ADMIN and SUPER-ADMIN', () => {
    const component = render([
      namespace('super', R.SUPER_ADMIN),
      namespace('admin', R.ADMIN),
      namespace('maintainer', R.MAINTAINER),
      namespace('member', R.MEMBER),
    ])

    expect(component.namespaces().map((ns) => ns.id)).toEqual(['super', 'admin'])
  })

  it('excludes a namespace where the caller is only MAINTAINER, even when it is requested through ?ns', () => {
    const component = render([namespace('maintainer', R.MAINTAINER), namespace('admin', R.ADMIN)], { ns: 'maintainer' })

    expect(component.namespaces().map((ns) => ns.id)).toEqual(['admin'])
    expect(component.groupsNamespaceId()).toBe('admin')
  })

  it('has no namespace to manage when the caller is only MAINTAINER or MEMBER', () => {
    const component = render([namespace('maintainer', R.MAINTAINER), namespace('member', R.MEMBER)])

    expect(component.namespaces()).toEqual([])
    expect(component.groupsNamespaceId()).toBeNull()
  })
})
