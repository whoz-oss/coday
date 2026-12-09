package io.whozoss.agentos.plugins.google

/** One page of a list, as a gateway returns it: the items and the opaque cursor of the next page, never shown to an agent. */
internal class Page<T>(val items: List<T>, val next: String?)

/** Page and item budgets of one tool call, shared by every list that call makes. */
internal class ListBudget(private val maxPages: Int, private val maxItems: Int) {
    private var pages = 0
    private var items = 0

    fun page() = requireGoverned(pages++ < maxPages, "LIMIT_EXCEEDED")

    fun item() = requireGoverned(++items <= maxItems, "LIMIT_EXCEEDED")
}

/**
 * Full pagination, inside the plugin: no result escapes until every page passed. Going over a budget, a repeated or
 * malformed cursor, or a failed page fails the whole list rather than returning part of it.
 */
internal object Paging {
    /** [counts] tells which items use the item budget: what the policy hides afterwards must not eat it. */
    fun <T> collect(budget: ListBudget, counts: (T) -> Boolean = { true }, fetch: (String?) -> Page<T>): List<T> {
        val all = mutableListOf<T>()
        val seen = mutableSetOf<String>()
        var cursor: String? = null
        do {
            budget.page()
            val page = fetch(cursor)
            page.items.forEach { item ->
                all.add(item)
                if (counts(item)) budget.item()
            }
            cursor = page.next?.also { value ->
                requireGoverned(value.length in 1..2048 && value.none { it.isISOControl() } && seen.add(value), "UPSTREAM_ERROR")
            }
        } while (cursor != null)
        return all
    }
}
