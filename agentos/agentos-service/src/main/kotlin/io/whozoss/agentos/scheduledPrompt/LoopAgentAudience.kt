package io.whozoss.agentos.scheduledPrompt

/**
 * The error of a loop agent that reaches several users: the loop would run once per user. One wording for the
 * scheduler (which fails the run) and for the test run (which refuses to simulate), so they never disagree.
 */
internal fun loopAgentReachesSeveralUsersMessage(userCount: Int): String =
    "The loop agent reaches $userCount users, so the loop would run $userCount times. " +
        "Deploy the loop agent to a single user."
