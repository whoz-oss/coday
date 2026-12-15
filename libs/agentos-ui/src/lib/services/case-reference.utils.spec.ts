import { caseLink, caseReference, parseCaseReference } from './case-reference.utils'

// The table of examples is shared with CaseReferenceUnitSpec.kt. Only the strict form is read on this side.
const ID = '0b6f3f5e-3c1a-4a43-9a6e-7d0c5b1f2a11'
const OTHER = '9c1d2e3f-4a5b-4c6d-8e7f-a1b2c3d4e5f6'

describe('case-reference.utils', () => {
  it('writes the reference in lower case', () => {
    expect(caseReference(ID)).toBe(`agentos://case/${ID}`)
  })

  it('reads the strict reference, the scheme in any case, with spaces around', () => {
    for (const text of [`agentos://case/${ID}`, `AGENTOS://CASE/${ID.toUpperCase()}`, `  agentos://case/${ID} \n`]) {
      expect(parseCaseReference(text)).toBe(ID)
    }
  })

  it('reads neither a bare UUID nor a link: they stay text in the interface', () => {
    for (const text of [
      ID,
      `/home?ns=${OTHER}&case=${ID}`,
      `/agentos/home?case=${ID}#frag`,
      `https://h/home?a=1&case=${ID}`,
    ]) {
      expect(parseCaseReference(text)).toBeNull()
    }
  })

  it('refuses what is not a reference', () => {
    for (const text of [
      `agentos://case/${ID}/x`,
      `agentos://case/${ID}?x=1`,
      `agentos://case/${ID}#x`,
      `agentos://namespace/${ID}`,
      `case:${ID}`,
      `case://${ID}`,
      'not-a-uuid',
      'agentos://case/not-a-uuid',
      `${ID}x`,
      '1-1-1-1-1',
      '/home?case=',
      '',
      '   ',
    ]) {
      expect(parseCaseReference(text)).toBeNull()
    }
    expect(parseCaseReference(null)).toBeNull()
    expect(parseCaseReference(undefined)).toBeNull()
  })

  it('builds the link that opens a case at the root of the app, without the legacy prefix', () => {
    expect(caseLink(ID)).toBe(`/home?case=${ID}`)
    expect(caseLink(ID)).not.toContain('/agentos')
  })
})
