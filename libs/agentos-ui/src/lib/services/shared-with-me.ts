/** The `?ns` value of the "Shared with me" view: not a namespace, never sent to the server. */
export const SHARED_WITH_ME_NS = 'shared'

export const SHARED_WITH_ME_LABEL = 'Shared with me'

export const isSharedWithMe = (ns: string | null | undefined): boolean => ns === SHARED_WITH_ME_NS
