package io.whozoss.factory.adapter.agentos

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class FactoryCaseTitleTest {
    @Test
    fun `instructions are a bounded excerpt when no explicit title exists`() {
        val instructions = "  Analyze   login\nfailures " + "x".repeat(120)

        assertThat(rootCaseTitle("https://whoz.atlassian.net/browse/WZ-35428", null, instructions))
            .isEqualTo("WZ-35428 Analyze login failures " + "x".repeat(77) + "…")
    }

    @Test
    fun `explicit title takes precedence over instructions`() {
        assertThat(rootCaseTitle("WZ-35428", " Review authentication ", "Analyze login failures"))
            .isEqualTo("WZ-35428 Review authentication")
    }

    @Test
    fun `github issue references prefix the title like a jira key`() {
        assertThat(rootCaseTitle("#1731", "Fix login", null)).isEqualTo("#1731 Fix login")
        assertThat(rootCaseTitle("1731", null, null)).isEqualTo("#1731")
        assertThat(rootCaseTitle("whoz-oss/coday#1731", null, "Analyze")).isEqualTo("whoz-oss/coday#1731 Analyze")
    }

    @Test
    fun `github and jira urls are reduced to their reference`() {
        assertThat(rootCaseTitle("https://github.com/whoz-oss/coday/issues/1731", "T", null))
            .isEqualTo("whoz-oss/coday#1731 T")
        assertThat(rootCaseTitle("https://whoz.atlassian.net/browse/WZ-35428", null, null)).isEqualTo("WZ-35428")
    }

    @Test
    fun `unrecognized ticket slugs never leak into the title`() {
        assertThat(rootCaseTitle("abc_slug", "T", null)).isEqualTo("T")
        assertThat(rootCaseTitle(null, null, null)).isNull()
    }
}
