import { MemberItem } from '@whoz-oss/agentos-api-client'
import {
  ALL_MENTION_HANDLE,
  everyoneAriaLabel,
  everyoneMention,
  filterMemberMentions,
  isReservedAgentName,
  matchesEveryone,
  memberHandle,
  memberMentions,
  mentionsEveryone,
  MemberMention,
} from './member-mention'

const member = (fields: Partial<MemberItem> & { id: string }): MemberItem =>
  ({ email: '', externalId: '', ...fields }) as MemberItem

describe('memberHandle', () => {
  it('is the email before its @', () => {
    expect(memberHandle(member({ id: 'u-1', email: 'alice.smith@example.com' }))).toBe('alice.smith')
  })

  it('falls back to the name without spaces, then to the id', () => {
    expect(memberHandle(member({ id: 'u-1', firstname: 'Alice', lastname: 'Smith' }))).toBe('AliceSmith')
    expect(memberHandle(member({ id: 'u-1' }))).toBe('u-1')
  })
})

describe('memberMentions', () => {
  const members = [
    member({ id: 'U-1', email: 'alice@example.com', firstname: 'Alice' }),
    member({ id: 'u-2', email: 'bob@example.com' }),
  ]

  it('leaves the current user out, whatever the letter case of the ids', () => {
    expect(memberMentions(members, 'u-1').map((m) => m.id)).toEqual(['u-2'])
  })

  it('keeps everyone while the current user is not known, with the best label', () => {
    expect(memberMentions(members, null).map((m) => m.label)).toEqual(['Alice', 'bob@example.com'])
  })
})

describe('filterMemberMentions', () => {
  const mentions = memberMentions(
    [
      member({ id: 'u-1', email: 'alice@example.com', firstname: 'Alice', lastname: 'Smith' }),
      member({ id: 'u-2', email: 'bob@example.com', firstname: 'Bob', lastname: 'Alison' }),
      member({ id: 'u-3', email: 'carol@example.com' }),
    ],
    null
  )

  it('lists everyone for a bare @', () => {
    expect(filterMemberMentions(mentions, '').map((m) => m.id)).toEqual(['u-1', 'u-2', 'u-3'])
  })

  it('puts the people whose handle, name or email starts with the prefix before the others', () => {
    expect(filterMemberMentions(mentions, 'ali').map((m) => m.id)).toEqual(['u-1', 'u-2'])
    expect(filterMemberMentions(mentions, 'ice').map((m) => m.id)).toEqual(['u-1'])
  })

  it('finds a person by a part of their name, after the ones that start with it', () => {
    expect(filterMemberMentions(mentions, 'smi').map((m) => m.id)).toEqual(['u-1'])
  })

  it('is empty when nobody matches, and caps the list', () => {
    expect(filterMemberMentions(mentions, 'zzz')).toEqual([])
    const many = memberMentions(
      Array.from({ length: 20 }, (_, i) => member({ id: `u-${i}`, email: `user${i}@example.com` })),
      null
    )
    expect(filterMemberMentions(many, 'user')).toHaveLength(8)
  })

  it('gives a member whose handle is `all` no row of their own, while the others stay', () => {
    const withAll = memberMentions(
      [
        member({ id: 'u-1', email: 'all@example.com', firstname: 'Allan' }),
        member({ id: 'u-2', email: 'alice@example.com' }),
      ],
      null
    )

    expect(filterMemberMentions(withAll, '').map((m) => m.id)).toEqual(['u-2'])
    expect(filterMemberMentions(withAll, 'al').map((m) => m.id)).toEqual(['u-2'])
  })
})

describe('isReservedAgentName', () => {
  it('is true for `all` in any case, and for nothing else', () => {
    for (const name of ['all', 'All', 'ALL']) expect(isReservedAgentName(name)).toBe(true)
    for (const name of ['allies', 'alle', 'al', '', ' all', null, undefined]) {
      expect(isReservedAgentName(name)).toBe(false)
    }
  })
})

describe('@all', () => {
  const mention = (id: string, label: string): MemberMention => ({
    id,
    handle: label.replace(/\s/g, ''),
    label,
    email: '',
  })
  const labels = (n: number) => Array.from({ length: n }, (_, i) => ({ label: `Person ${i + 1}` }))

  it('is the handle `all`, as on the server', () => {
    expect(ALL_MENTION_HANDLE).toBe('all')
  })

  describe('everyoneMention', () => {
    it('is null below two recipients', () => {
      expect(everyoneMention([], new Map())).toBeNull()
      expect(everyoneMention([mention('u-1', 'Alice Smith')], new Map())).toBeNull()
    })

    it('keeps the order of the members, with their initials and their avatar by lowercase id', () => {
      const result = everyoneMention(
        [mention('U-1', 'Alice Smith'), mention('u-2', 'bob@example.com')],
        new Map([['u-1', 'https://img/alice.png']])
      )

      expect(result?.people).toEqual([
        { id: 'U-1', label: 'Alice Smith', initials: 'AS', avatarUrl: 'https://img/alice.png' },
        { id: 'u-2', label: 'bob@example.com', initials: 'BO', avatarUrl: null },
      ])
    })

    it('falls back on a question mark when a label has no letters', () => {
      const result = everyoneMention([mention('u-1', '@'), mention('u-2', 'Bob')], new Map())

      expect(result?.people[0]?.initials).toBe('?')
    })

    it('keeps a member whose handle is `all` among the recipients', () => {
      const result = everyoneMention([{ ...mention('u-1', 'Allan'), handle: 'all' }, mention('u-2', 'Bob')], new Map())

      expect(result?.people.map((p) => p.id)).toEqual(['u-1', 'u-2'])
    })
  })

  describe('matchesEveryone', () => {
    it('accepts what can still become all, in any case, and nothing', () => {
      for (const prefix of ['', 'a', 'al', 'all', 'AL', 'All']) expect(matchesEveryone(prefix)).toBe(true)
    })

    it('refuses anything else', () => {
      for (const prefix of ['alx', 'b', 'alle', 'all ']) expect(matchesEveryone(prefix)).toBe(false)
    })
  })

  describe('mentionsEveryone', () => {
    it('recognises the token as the server does', () => {
      for (const text of ['@all', 'hi @ALL!', '@all, please', 'ok @All.', 'a\n@all', '@all@bob']) {
        expect(mentionsEveryone(text)).toBe(true)
      }
    })

    it('ignores what the server does not read as @all', () => {
      for (const text of ['mail@all.com', '@allison', "@all's", 'all', '@al', 'x@all', '@all.com', 'see (@all)']) {
        expect(mentionsEveryone(text)).toBe(false)
      }
    })
  })

  describe('everyoneAriaLabel', () => {
    it('lists the three people of a small case', () => {
      expect(everyoneAriaLabel(labels(3))).toBe('Mention all 3 members: Person 1, Person 2 and Person 3')
    })

    it('lists four people without counting others', () => {
      expect(everyoneAriaLabel(labels(4))).toBe('Mention all 4 members: Person 1, Person 2, Person 3 and Person 4')
    })

    it('counts the others past four, in the singular then the plural', () => {
      expect(everyoneAriaLabel(labels(5))).toBe(
        'Mention all 5 members: Person 1, Person 2, Person 3, Person 4 and 1 other'
      )
      expect(everyoneAriaLabel(labels(12))).toBe(
        'Mention all 12 members: Person 1, Person 2, Person 3, Person 4 and 8 others'
      )
    })
  })
})
