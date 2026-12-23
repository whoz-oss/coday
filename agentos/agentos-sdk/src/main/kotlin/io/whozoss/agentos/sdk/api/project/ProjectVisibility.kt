package io.whozoss.agentos.sdk.api.project

import io.swagger.v3.oas.annotations.media.Schema

/**
 * Who can see that a project exists. It never changes who can read its content: that stays reserved to the project
 * members, whatever the visibility.
 */
@Schema(
    name = "ProjectVisibility",
    description =
        "PUBLIC: every member of the namespace sees that the project exists (name, description, own role). " +
            "PRIVATE: only the project members, the namespace admins and the super-admins see that it exists; " +
            "for everyone else it is not listed and appears nowhere. The content is reserved to the project members " +
            "in both cases.",
)
enum class ProjectVisibility {
    PUBLIC,
    PRIVATE,
}
