package io.whozoss.agentos.testutil

import com.fasterxml.jackson.databind.ObjectMapper
import io.whozoss.agentos.config.yamlExportObjectMapper

/**
 * Creates a [ObjectMapper] instance identical to the `yamlExportMapper` Spring bean
 * defined in [io.whozoss.agentos.config.ObjectMapperConfiguration]: both delegate to
 * [yamlExportObjectMapper], so tests always use the production configuration.
 *
 * Used by controller unit tests that instantiate controllers directly (without Spring
 * context) and need to pass the export mapper as a constructor argument.
 */
fun yamlExportMapper(): ObjectMapper = yamlExportObjectMapper()
