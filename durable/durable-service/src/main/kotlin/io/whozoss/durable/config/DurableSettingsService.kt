package io.whozoss.durable.config

import io.whozoss.durable.domain.DurableSettings
import io.whozoss.durable.store.SettingsRepository
import org.springframework.stereotype.Service
import java.net.URI
import java.time.Clock

@Service
class DurableSettingsService(
    private val properties: DurableProperties,
    private val repository: SettingsRepository? = null,
    private val clock: Clock = Clock.systemUTC(),
) {
    @Volatile private var cached: DurableSettings? = null

    fun current(): DurableSettings = cached ?: repository?.load()?.also { cached = it } ?: defaults()

    fun update(input: DurableSettings): DurableSettings {
        validate(input)
        val saved = input.copy(updatedAt = clock.instant())
        cached = repository?.save(saved) ?: saved
        return cached!!
    }

    /** The settings the service starts with when nothing is saved: its start-up properties. */
    fun defaults() = DurableSettings(
        schedulerAgentConfigId = properties.agentos.agentConfigId,
        supervisorNamespaceId = properties.supervisor.namespaceId,
        supervisorAgent = properties.supervisor.agent,
        defaultArchitectAgent = properties.diagnosis.defaultArchitectAgent,
        jiraIntegration = properties.jira.integrationName,
        jiraSiteUrl = properties.jira.siteUrl,
        jiraIssueType = properties.jira.issueType,
        jiraMaxResults = properties.jira.maxResults,
        datadogIntegration = properties.datadog.integration,
        datadogDefaultSite = properties.datadog.site,
        githubIntegration = properties.github.integrationName,
        githubWebHosts = properties.github.webHosts,
        slackIntegration = properties.slack.integration,
        slackTool = properties.slack.tool,
        judgeIntegration = properties.judge.integration,
        judgeOperation = properties.judge.operation,
        judgeModel = properties.judge.model.ifBlank { "typesafe/jev-1.14.0" },
        judgeMaxCallsPerSweep = properties.judge.maxCallsPerSweep,
        factoryIntegration = properties.factory.integration,
        factoryAuthoringIntegration = properties.factory.authoringIntegration,
        agentWorkflowTypes = properties.security.agentWorkflowTypes,
        diagnosisMaxStartsPerSweep = properties.diagnosis.maxStartsPerSweep,
        diagnosisMaxInFlight = properties.diagnosis.maxInFlight,
        diagnosisMaxPerDay = properties.diagnosis.maxPerDay,
    )

    private fun validate(s: DurableSettings) {
        require(s.judgeOperation in setOf("ask", "askChat")) { "judgeOperation must be ask or askChat" }
        listOf(s.jiraMaxResults, s.judgeMaxCallsPerSweep, s.diagnosisMaxStartsPerSweep, s.diagnosisMaxInFlight, s.diagnosisMaxPerDay)
            .forEach { require(it > 0) { "quota values must be positive" } }
        if (s.jiraSiteUrl.isNotBlank()) require(validUrl(s.jiraSiteUrl)) { "jiraSiteUrl must be an http(s) URL" }
        if (s.datadogDefaultSite.isNotBlank()) require(validHost(s.datadogDefaultSite)) { "datadogDefaultSite must be a host" }
        if (s.githubWebHosts.isNotBlank()) s.githubWebHosts.split(',', ';').map(String::trim).filter(String::isNotBlank)
            .forEach { require(validHost(it)) { "githubWebHosts must contain hosts" } }
    }

    private fun validUrl(value: String): Boolean = runCatching { URI(value).let { it.scheme in setOf("http", "https") && !it.host.isNullOrBlank() } }.getOrDefault(false)
    private fun validHost(value: String): Boolean = !value.contains(Regex("[/:\\s]")) && value.contains('.')
}
