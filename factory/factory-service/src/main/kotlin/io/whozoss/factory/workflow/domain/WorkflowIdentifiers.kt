package io.whozoss.factory.workflow.domain

object WorkflowIdentifiers {
    /** Workflow ids and types; also guards the relaunch identity seed (no `|`). */
    val WORKFLOW_ID_PATTERN = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")
}
