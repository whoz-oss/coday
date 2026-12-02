package io.whozoss.agentos.pagination

import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.sdk.api.common.CursorPaged
import io.whozoss.agentos.sdk.api.common.CursorPagination
import java.util.Base64

/** One page of a list sorted by key, with the cursor of the next page (null on the last). */
data class KeysetPage<T>(
    val items: List<T>,
    val next: String?,
)

/** Keyset paging over a list sorted by a unique string key ascending; the cursor carries only the last key returned. */
object KeysetPaging {
    private const val CURSOR_PREFIX = "key1"

    /**
     * [fetch] returns up to `size` rows sorted by key, strictly after `afterKey` (null: from the start).
     * One extra row is asked for, to know whether a next page exists.
     */
    fun <T> read(
        request: CursorPaged,
        keyOf: (T) -> String,
        fetch: (afterKey: String?, size: Int) -> List<T>,
    ): KeysetPage<T> {
        val pageSize = request.limit ?: CursorPagination.DEFAULT_LIMIT
        val rows = fetch(decode(request.next), pageSize + 1)
        val items = rows.take(pageSize)
        return KeysetPage(items, items.lastOrNull()?.takeIf { rows.size > pageSize }?.let { encode(keyOf(it)) })
    }

    private fun encode(key: String) = Base64.getUrlEncoder().withoutPadding().encodeToString("$CURSOR_PREFIX:$key".toByteArray())

    // The key comes last: it may be blank or contain ':'.
    private fun decode(cursor: String?): String? =
        cursor?.takeIf { it.isNotEmpty() }?.let {
            val parts = runCatching { String(Base64.getUrlDecoder().decode(it)) }.getOrNull()?.split(":", limit = 2)
            if (parts?.size == 2 && parts[0] == CURSOR_PREFIX) parts[1] else throw BadRequestException("Invalid cursor")
        }
}
