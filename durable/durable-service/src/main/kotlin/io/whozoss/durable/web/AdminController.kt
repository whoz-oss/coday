package io.whozoss.durable.web

import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.config.DurableSettingsService
import io.whozoss.durable.domain.DurableSettings
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/** [defaults]: what the service would use with nothing saved (its start-up properties), so the page can say what was changed. */
data class AdminSettingsView(val settings: DurableSettings, val environment: AdminEnvironmentView, val defaults: DurableSettings? = null)
data class AdminEnvironmentView(
    val agentOsUrl: String,
    val factoryUrl: String,
    val localSteeringEnabled: Boolean,
    val localOwner: String?,
    val persistenceMode: String,
)

@RestController
@RequestMapping("/api/durable/admin/settings")
class AdminController(private val settings: DurableSettingsService, private val properties: DurableProperties) {
    @GetMapping fun get(): AdminSettingsView = view(settings.current())
    @PutMapping fun put(@RequestBody input: DurableSettings): AdminSettingsView = view(settings.update(input))

    private fun view(value: DurableSettings) = AdminSettingsView(value, AdminEnvironmentView(
        agentOsUrl = properties.agentos.url,
        factoryUrl = properties.factory.url,
        localSteeringEnabled = properties.security.localSteeringEnabled,
        localOwner = properties.security.localOwner.ifBlank { null },
        persistenceMode = properties.persistence.mode,
    ), settings.defaults())
}
