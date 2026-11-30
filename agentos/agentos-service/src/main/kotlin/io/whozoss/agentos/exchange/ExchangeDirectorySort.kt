package io.whozoss.agentos.exchange

/**
 * Order of the entries returned when browsing one directory of the file exchange.
 *
 * In both orders the sub-directories come first, then the files. It lives in the service and not in
 * the SDK because the browse endpoints are not part of the `ExchangeApi` contract.
 */
enum class ExchangeDirectorySort {
    /** Alphabetical, case-insensitive. The default, and the only order older clients know. */
    NAME,

    /** Most recently modified first, entries without a modification time last, ties by name. */
    MODIFIED,
}
