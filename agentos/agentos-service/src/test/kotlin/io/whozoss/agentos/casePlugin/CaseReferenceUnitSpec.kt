package io.whozoss.agentos.casePlugin

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import java.util.UUID

/**
 * Unit tests for [CaseReference]. The table of examples is shared with the TypeScript spec of the user interface
 * (`case-reference.utils.spec.ts`), where only the strict form is read.
 */
class CaseReferenceUnitSpec :
    StringSpec({
        val id: UUID = UUID.fromString("0b6f3f5e-3c1a-4a43-9a6e-7d0c5b1f2a11")
        val other: UUID = UUID.fromString("9c1d2e3f-4a5b-4c6d-8e7f-a1b2c3d4e5f6")

        "of writes the reference in lower case" {
            CaseReference.of(id) shouldBe "agentos://case/0b6f3f5e-3c1a-4a43-9a6e-7d0c5b1f2a11"
        }

        "parse reads the strict reference, the scheme in any case, with spaces around" {
            listOf(
                "agentos://case/$id",
                "AGENTOS://CASE/${id.toString().uppercase()}",
                "  agentos://case/$id \n",
            ).forEach { CaseReference.parse(it) shouldBe id }
        }

        "parse reads a bare UUID" {
            CaseReference.parse(id.toString()) shouldBe id
            CaseReference.parse(" ${id.toString().uppercase()} ") shouldBe id
        }

        "parse reads a link whose query has a case parameter, whatever its path" {
            listOf(
                "/home?ns=$other&case=$id",
                "/agentos/home?case=$id#frag",
                "https://h/home?a=1&case=$id",
                "/home?case=$id&ns=$other",
            ).forEach { CaseReference.parse(it) shouldBe id }
        }

        "parse takes the first case parameter that is a UUID" {
            CaseReference.parse("/home?case=nope&case=$id") shouldBe id
        }

        "parse refuses what is not a reference" {
            listOf(
                "agentos://case/$id/x",
                "agentos://case/$id?x=1",
                "agentos://case/$id#x",
                "agentos://namespace/$id",
                "case:$id",
                "case://$id",
                "not-a-uuid",
                "agentos://case/not-a-uuid",
                "${id}x",
                "1-1-1-1-1",
                "/home?case=",
                "/home?case=nope",
                "/home?ns=$other",
                "",
                "   ",
            ).forEach { CaseReference.parse(it) shouldBe null }
            CaseReference.parse(null) shouldBe null
        }
    })
