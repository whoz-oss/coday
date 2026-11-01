package io.whozoss.durable.factory

import com.fasterxml.jackson.databind.ObjectMapper
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.Test

class FactoryClientTest {
    private val json = ObjectMapper()

    @Test
    fun `the pull request Factory read from its open-pull-request evidence wins`() {
        val data = json.readTree(
            """{"state":"existing","pullRequest":{"url":"https://github.com/acme/api/pull/42","number":42,"stepId":"open-pr"},
               "note":"see https://github.com/acme/api/pull/7"}""",
        )
        assertEquals("https://github.com/acme/api/pull/42" to 42, FactoryClient.pullRequestOf(data))
    }

    @Test
    fun `a number missing from the declared PR is read from its URL`() {
        val data = json.readTree("""{"pullRequest":{"url":"https://github.com/acme/api/pull/9"}}""")
        assertEquals("https://github.com/acme/api/pull/9" to 9, FactoryClient.pullRequestOf(data))
    }

    @Test
    fun `without a declared PR, the last URL in the document is the fallback`() {
        val data = json.readTree("""{"pullRequest":null,"a":"https://github.com/acme/api/pull/3","b":"https://github.com/acme/api/pull/5"}""")
        assertEquals("https://github.com/acme/api/pull/5" to 5, FactoryClient.pullRequestOf(data))
        assertNull(FactoryClient.pullRequestOf(json.readTree("""{"status":"running"}""")))
    }
}
