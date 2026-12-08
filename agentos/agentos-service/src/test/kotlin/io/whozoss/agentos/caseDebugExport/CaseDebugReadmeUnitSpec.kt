package io.whozoss.agentos.caseDebugExport

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.string.shouldContain
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import java.time.Instant
import java.util.UUID

/** Unit tests for [CaseDebugReadme]: links that hold whatever the names, and the agents left out. */
class CaseDebugReadmeUnitSpec :
    StringSpec({
        val caseId = UUID.randomUUID()

        fun manifest(
            title: String,
            missingAgents: List<CaseDebugManifest.MissingAgent> = emptyList(),
        ) = CaseDebugManifest(
            exportedAt = Instant.parse("2026-12-08T09:00:00Z"),
            exportedBy = UUID.randomUUID(),
            agentosVersion = null,
            rootCaseId = caseId,
            cases =
                listOf(
                    CaseDebugManifest.Case(
                        id = caseId,
                        parentCaseId = null,
                        title = title,
                        status = CaseStatus.IDLE,
                        namespaceId = UUID.randomUUID(),
                        depth = 0,
                        directory = "cases/$caseId",
                        eventCount = 3,
                        usageRecordCount = 0,
                    ),
                ),
            omittedSubCases = 0,
            agents = emptyList(),
            missingAgents = missingAgents,
            integrations = emptyList(),
            anomalies = emptyList(),
        )

        "a case title with brackets or line breaks keeps its link working" {
            val readme = CaseDebugReadme.render(manifest("Fix [urgent]\nlogin"))

            readme shouldContain "- [Fix \\[urgent\\] login](cases/$caseId/timeline.md)"
        }

        "an agent that is not in the archive is listed with the reason" {
            val readme =
                CaseDebugReadme.render(
                    manifest(
                        "Build",
                        listOf(CaseDebugManifest.MissingAgent("Reviewer", null, CaseDebugManifest.MissingAgent.Reason.NOT_READABLE)),
                    ),
                )

            readme shouldContain "- Reviewer · not in the archive: the exporting user may not read it"
        }
    })
