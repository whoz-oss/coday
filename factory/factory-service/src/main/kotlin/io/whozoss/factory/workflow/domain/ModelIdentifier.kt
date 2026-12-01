package io.whozoss.factory.workflow.domain

/** Bounded AgentOS alias or API model name; AgentOS remains the authority on existence. */
object ModelIdentifier {
    val PATTERN = Regex("^(?!.*://)[A-Za-z0-9][A-Za-z0-9._:/-]{0,127}$")

    fun isValid(value: Any?): Boolean = value is String && PATTERN.matches(value)
}
