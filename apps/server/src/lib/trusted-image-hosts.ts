/**
 * The hosts whose remote images the client may show (`CODAY_TRUSTED_IMAGE_HOSTS`), read once at startup.
 *
 * One entry is an exact host name (`images.example.com`) or a `*.` suffix (`*.example.com`, the subdomains of
 * `example.com` and not `example.com` itself). Nothing else is accepted: no scheme, port or path, and no suffix that is
 * a single label (`*.com`), which would trust a whole top-level domain. An entry that is not acceptable is dropped and
 * reported, never guessed at.
 */

const LABEL = '[a-z0-9](?:[a-z0-9-]*[a-z0-9])?'
const EXACT_HOST = new RegExp(`^${LABEL}(?:\\.${LABEL})*$`)
const SUFFIX_HOST = new RegExp(`^\\*\\.${LABEL}(?:\\.${LABEL})+$`)

export interface TrustedImageHosts {
  /** The accepted entries, lower-case, without duplicates, in the order they were given. */
  hosts: string[]
  /** The entries that were dropped. */
  rejected: string[]
}

/** Parses a comma-separated list of hosts. An unset or empty value trusts no host. */
export function parseTrustedImageHosts(raw: string | undefined): TrustedImageHosts {
  const hosts: string[] = []
  const rejected: string[] = []
  for (const item of (raw ?? '').split(',')) {
    const entry = item.trim().toLowerCase()
    if (!entry) continue
    if (!EXACT_HOST.test(entry) && !SUFFIX_HOST.test(entry)) rejected.push(entry)
    else if (!hosts.includes(entry)) hosts.push(entry)
  }
  return { hosts, rejected }
}
