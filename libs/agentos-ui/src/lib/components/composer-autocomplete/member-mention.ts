import { MemberItem } from '@whoz-oss/agentos-api-client'
import { initialsOf } from '../case-chat/case-presence'
import { memberLabel } from '../namespace-members/namespace-members.util'

/**
 * A person of a shared case that the composer can mention with `@`. Mentioning someone is plain text for the
 * conversation: it never calls an agent.
 */
export interface MemberMention {
  /** User id of the member. */
  id: string
  /** What is typed after the `@`: no whitespace and no `@`, so that it fits the mention syntax. */
  handle: string
  /** Best name for the member: "First Last", else the email. */
  label: string
  email: string
}

/** At most this many people are suggested at once, so that the agents stay in sight. */
const MAX_SUGGESTIONS = 8

/**
 * The reserved handle that names every member of the case (`@all`). Keep it identical to `ALL_MENTION_HANDLE` of the
 * server (`CaseMentionService.kt`).
 */
export const ALL_MENTION_HANDLE = 'all'

/** The `@all` row is offered from this many recipients: with fewer, naming each person is as quick. */
export const MIN_EVERYONE = 2

/** One recipient of `@all`, as the avatar stack shows them. */
export interface EveryonePerson {
  id: string
  label: string
  initials: string
  avatarUrl: string | null
}

/** Everyone `@all` notifies: the members of the case but the current user, in the order of the member list. */
export interface EveryoneMention {
  people: EveryonePerson[]
}

/**
 * The payload emitted when the `@all` row is picked. It is an output value only: `@all` is never an entry of the
 * mentionable members.
 */
export const EVERYONE_MENTION: MemberMention = {
  id: ALL_MENTION_HANDLE,
  handle: ALL_MENTION_HANDLE,
  label: 'All members',
  email: '',
}

/**
 * A mention of `@all` as the server reads it (`MENTION` and `TRAILING_PUNCTUATION` of `CaseMentionService.kt`): at the
 * start of the text or after whitespace, the word ending at whitespace, another `@` or the end, without the
 * punctuation that ends a sentence. Keep it in line with ALL_MENTION_HANDLE.
 */
const ALL_TOKEN = /(?:^|\s)@all[.,;:!?)]*(?=[\s@]|$)/i

/**
 * Whether an agent name is the reserved `all` (any case). In a shared case such an agent (a legacy one, since the server
 * now refuses the name) is neither suggested nor addressed: `@all` always means every member.
 */
export function isReservedAgentName(name: string | null | undefined): boolean {
  return (name ?? '').toLowerCase() === ALL_MENTION_HANDLE
}

/** The email before its `@`, else the label without its spaces, else the id. */
export function memberHandle(
  member: Pick<MemberItem, 'id' | 'email' | 'firstname' | 'lastname' | 'externalId'>
): string {
  const fromEmail = member.email?.split('@')[0] ?? ''
  const raw = fromEmail || memberLabel(member)
  return raw.replace(/[\s@]+/g, '') || member.id
}

/** The people of the case who can be mentioned: everyone but the current user. */
export function memberMentions(
  members: readonly MemberItem[],
  currentUserId: string | null | undefined
): MemberMention[] {
  return members
    .filter((member) => !currentUserId || member.id.toLowerCase() !== currentUserId.toLowerCase())
    .map((member) => ({
      id: member.id,
      handle: memberHandle(member),
      label: memberLabel(member) || member.id,
      email: member.email ?? '',
    }))
}

/**
 * The people matching what is typed after the `@`: those whose handle, name or email starts with it come first. A member
 * whose handle is `all` gets no row of their own (`@all` would reach everyone): they stay a recipient of `@all`.
 */
export function filterMemberMentions(members: readonly MemberMention[], prefix: string): MemberMention[] {
  const wanted = prefix.toLowerCase()
  const fields = (member: MemberMention) => [member.handle, member.label, member.email].map((f) => f.toLowerCase())
  const candidates = members.filter((member) => member.handle.toLowerCase() !== ALL_MENTION_HANDLE)
  const starting = candidates.filter((member) => fields(member).some((field) => field.startsWith(wanted)))
  const containing = candidates.filter(
    (member) => !starting.includes(member) && fields(member).some((field) => field.includes(wanted))
  )
  return [...starting, ...containing].slice(0, MAX_SUGGESTIONS)
}

/**
 * Everyone `@all` would notify, from the [mentions] of the case (already without the current user, in the order of the
 * member list) and the Gravatar of each member by lowercase id. Null below [MIN_EVERYONE]: the row is not offered.
 */
export function everyoneMention(
  mentions: readonly MemberMention[],
  avatars: ReadonlyMap<string, string>
): EveryoneMention | null {
  return mentions.length < MIN_EVERYONE
    ? null
    : {
        people: mentions.map((mention) => ({
          id: mention.id,
          label: mention.label,
          initials: initialsOf(mention.label) || '?',
          avatarUrl: avatars.get(mention.id.toLowerCase()) ?? null,
        })),
      }
}

/** Whether what is typed after the `@` can still become `all`: a prefix of it, including nothing. */
export function matchesEveryone(prefix: string): boolean {
  return ALL_MENTION_HANDLE.startsWith(prefix.toLowerCase())
}

/** Whether [text] contains an `@all` mention, that the server will turn into a notification of every member. */
export function mentionsEveryone(text: string): boolean {
  return ALL_TOKEN.test(text)
}

/**
 * The accessible name of the `@all` row: "Mention all 3 members: A, B and C". Past [max] people the others are counted:
 * "Mention all 12 members: A, B, C, D and 8 others".
 */
export function everyoneAriaLabel(people: readonly { label: string }[], max = 4): string {
  const names = people.slice(0, max).map((person) => person.label)
  const others = people.length - names.length
  const list =
    others > 0
      ? `${names.join(', ')} and ${others} other${others > 1 ? 's' : ''}`
      : names.length > 1
        ? `${names.slice(0, -1).join(', ')} and ${names[names.length - 1]}`
        : names.join('')
  return `Mention all ${people.length} members: ${list}`
}
