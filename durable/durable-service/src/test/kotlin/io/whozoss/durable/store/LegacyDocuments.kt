package io.whozoss.durable.store

/** JSON documents as the version before the generalisation (LogSource / Incident / LogGroup) stored them. */
object LegacyDocuments {
    const val WATCH = """{"id":"old","name":"Old","namespaceId":"ns","owner":"me@example.com",
        "dashboard":{"dashboardId":"abc-def-ghi","title":"API errors","url":"https://app.datadoghq.eu/dashboard/abc-def-ghi"},
        "sources":[{"id":"1","widgetId":"1","title":"errors","query":"env:prod","enabled":true,"cursor":"2026-01-01T10:00:00Z"}],
        "schedule":{"everyMinutes":15,"days":[]},
        "rules":{"minOccurrences":5,"criticalScore":0.7},
        "actions":{"mode":"FIX","jiraProjectKey":"BUG","slackChannel":"#alerts","workflowType":"bug-fix"},
        "status":"ACTIVE","createdAt":"2026-01-01T09:00:00Z","updatedAt":"2026-01-01T09:00:00Z"}"""

    const val INCIDENT = """{"id":"oi","watchId":"old","fingerprint":"fp","service":"api","errorType":"BoomException",
        "pattern":"Order failed for user <n>","sourceId":"1","category":"CODE","criticality":0.9,"critical":true,
        "impact":1.5,"status":"TICKETED","occurrences":5,"lastWindowOccurrences":5,
        "firstSeen":"2026-01-01T09:50:00Z","lastSeen":"2026-01-01T09:55:00Z",
        "samples":[{"timestamp":"2026-01-01T09:55:00Z","service":"api","status":"error","message":"Order failed","host":"h","logId":"l1"}],
        "verdicts":[{"command":"criticality","version":"1","value":"0.90","score":0.9,"reason":"fake","at":"2026-01-01T09:56:00Z"}],
        "history":[{"status":"DETECTED","at":"2026-01-01T09:56:00Z","note":"detected"}],
        "jiraKey":"BUG-1","reopenCount":0,"datadogUrl":"https://dd/logs?q=env:prod",
        "createdAt":"2026-01-01T09:56:00Z","updatedAt":"2026-01-01T09:57:00Z"}"""

    /** The GATHER checkpoint of a sweep in flight: `groups`, with the log fields at the top level. */
    const val GATHER_CHECKPOINT = """{"events":5,"truncatedSources":0,"windowFrom":"2026-01-01T09:00:00Z","windowTo":"2026-01-01T10:00:00Z",
        "groups":[{"fingerprint":"fp","service":"api","errorType":"BoomException","pattern":"Order failed","frames":[],
        "sourceId":"1","sourceQuery":"env:prod","status":"error","count":5,
        "firstSeen":"2026-01-01T09:50:00Z","lastSeen":"2026-01-01T09:55:00Z",
        "samples":[{"timestamp":"2026-01-01T09:55:00Z","service":"api","status":"error","message":"Order failed"}]}]}"""
}
