package io.whozoss.agentos.casePlugin

/**
 * Why a start was refused: a business rule, never a failure. The name is the stable `errorType` the
 * starter tools report.
 */
enum class CaseStarterRefusal {
    /**
     * The calling case was itself started by another case, or was delegated from a case that was: a started case
     * cannot start another one, so starts never chain.
     */
    START_DEPTH_EXCEEDED,

    /**
     * Only an ADMIN of the namespace (federation) can start a case for another user. Also given when the caller cannot
     * create a case in the chosen destination: a project they cannot contribute to, or the namespace level.
     */
    FORBIDDEN,

    /** The target user does not exist. */
    TARGET_USER_NOT_FOUND,

    /** The target user cannot read the namespace. */
    TARGET_NO_ACCESS,

    /** The agent is unknown, disabled or not deployed to the target user: the three look the same. */
    AGENT_NOT_AVAILABLE,

    /**
     * The requested project is unknown, removed, of another namespace, or not readable by the caller: the four look the
     * same, so that the existence of a project is not leaked.
     */
    PROJECT_NOT_FOUND,
}
