package io.whozoss.agentos.pagination

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.datatest.withData
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.sdk.api.common.CursorPageRequest
import java.util.Base64

class KeysetPagingUnitSpec :
    StringSpec({
        val sorted = (1..10).map { "id-%02d".format(it) }

        /** Reads one page over [rows] with a fetch that, like the repositories, honours the cursor and the size. */
        fun read(
            rows: List<String> = sorted,
            limit: Int? = null,
            next: String? = null,
            asked: MutableList<Pair<String?, Int>> = mutableListOf(),
        ) = KeysetPaging.read(
            request = CursorPageRequest(limit, next),
            keyOf = { it: String -> it },
            fetch = { after, size ->
                asked += after to size
                rows.filter { after == null || it > after }.take(size)
            },
        )

        "walks first, middle and last pages, each starting strictly after the previous page's last id" {
            val asked = mutableListOf<Pair<String?, Int>>()
            val first = read(limit = 4, asked = asked)
            val middle = read(limit = 4, next = first.next, asked = asked)
            val last = read(limit = 4, next = middle.next, asked = asked)

            listOf(first, middle, last).map { it.items } shouldContainExactly listOf(sorted.take(4), sorted.subList(4, 8), sorted.drop(8))
            asked.map { it.first } shouldContainExactly listOf(null, "id-04", "id-08")
            last.next shouldBe null
        }

        "asks for one extra row, so a result that is an exact multiple of the limit ends with a null next" {
            val asked = mutableListOf<Pair<String?, Int>>()
            val first = read(sorted.take(8), limit = 4, asked = asked)
            val last = read(sorted.take(8), limit = 4, next = first.next, asked = asked)

            asked.map { it.second } shouldContainExactly listOf(5, 5)
            last.items shouldContainExactly sorted.subList(4, 8)
            last.next shouldBe null
        }

        "defaults the limit to 100" {
            val asked = mutableListOf<Pair<String?, Int>>()

            read(limit = null, asked = asked)

            asked.single().second shouldBe 101
        }

        "an empty result has no items and no cursor" {
            val page = read(emptyList(), limit = 4)

            page.items shouldContainExactly emptyList()
            page.next shouldBe null
        }

        withData(
            nameFn = { "a cursor round-trips the key '$it'" },
            "", " ", "é-ü", "日本語", "a:b/c+d=", ":", "7:x",
        ) { key ->
            val first = KeysetPaging.read(CursorPageRequest(1), { it: String -> it }, { _, _ -> listOf(key, "next-row") })
            var resumedAfter: String? = "unset"

            KeysetPaging.read(CursorPageRequest(1, first.next), { it: String -> it }, { after, _ -> resumedAfter = after; emptyList() })

            resumedAfter shouldBe key
        }

        "the cursor carries only the last key, behind a versioned prefix" {
            val next = read(limit = 4).next!!

            String(Base64.getUrlDecoder().decode(next)) shouldBe "key1:id-04"
        }

        fun cursor(raw: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(raw.toByteArray())

        withData(
            nameFn = { "rejects the cursor $it with 400" },
            "***not base64***", cursor("id-03"), cursor("key1"), cursor("after:id-03"), cursor("after:5:id-03"),
        ) { badCursor ->
            shouldThrow<BadRequestException> { read(next = badCursor) }
        }
    })
