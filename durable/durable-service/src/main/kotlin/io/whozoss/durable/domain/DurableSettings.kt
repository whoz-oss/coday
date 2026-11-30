package io.whozoss.durable.domain

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import java.time.Instant

/** Runtime configuration persisted by durable. Integration credentials always stay in AgentOS. */
@JsonIgnoreProperties(ignoreUnknown = true)
data class DurableSettings(
    val schedulerAgentConfigId: String = "",
    val supervisorNamespaceId: String = "",
    val supervisorAgent: String = "Supervisor",
    val defaultArchitectAgent: String = "Architect",
    val jiraIntegration: String = "ATLASSIAN_JIRA",
    val jiraSiteUrl: String = "",
    val jiraIssueType: String = "Bug",
    val jiraMaxResults: Int = 50,
    val datadogIntegration: String = "DATADOG",
    val datadogDefaultSite: String = "datadoghq.eu",
    val githubIntegration: String = "GITHUB",
    val githubWebHosts: String = "github.com",
    val slackIntegration: String = "SLACK",
    val slackTool: String = "postMessage",
    val judgeIntegration: String = "JEV",
    val judgeOperation: String = "askChat",
    val judgeModel: String = "typesafe/jev-1.14.0",
    val judgeMaxCallsPerSweep: Int = 60,
    val factoryIntegration: String = "FACTORY_WORKSTREAM",
    val factoryAuthoringIntegration: String = "FACTORY_AUTHORING",
    val agentWorkflowTypes: String = "bug-fix,accessibility-ticket",
    val diagnosisMaxStartsPerSweep: Int = 2,
    val diagnosisMaxInFlight: Int = 3,
    val diagnosisMaxPerDay: Int = 20,
    val updatedAt: Instant? = null,
)
