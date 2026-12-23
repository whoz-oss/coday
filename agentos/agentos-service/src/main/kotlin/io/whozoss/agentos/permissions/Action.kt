package io.whozoss.agentos.permissions

/**
 * Represents the types of actions that can be performed on entities.
 * Used in permission checks to determine if a user can perform a specific action.
 *
 * [minimumRelation] is the one place that maps an action to the weakest [PermissionRelation] allowed to
 * perform it; every stronger relation passes too (ADMIN > MAINTAINER > MEMBER, see [PermissionRelation]).
 */
enum class Action(
    val minimumRelation: PermissionRelation,
) {
    /**
     * Read action - view/retrieve entity data
     */
    READ(PermissionRelation.MEMBER),

    /**
     * Maintain action - configure a namespace's shared content (agents, prompts, skills, scheduled prompts,
     * exchange files, tool console) without administering the namespace. Met by a namespace MAINTAINER or ADMIN.
     */
    MAINTAIN(PermissionRelation.MAINTAINER),

    /**
     * Write action - create/update entity data
     */
    WRITE(PermissionRelation.ADMIN),

    /**
     * Delete action - remove entity
     */
    DELETE(PermissionRelation.ADMIN),
}
