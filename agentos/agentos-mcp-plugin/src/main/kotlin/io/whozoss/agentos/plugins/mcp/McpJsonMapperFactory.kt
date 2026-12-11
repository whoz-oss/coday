package io.whozoss.agentos.plugins.mcp

import io.modelcontextprotocol.json.McpJsonMapper
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper
import io.modelcontextprotocol.json.schema.JsonSchemaValidator
import io.modelcontextprotocol.json.schema.jackson3.DefaultJsonSchemaValidator
import io.modelcontextprotocol.spec.McpSchema
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.type.TypeFactory

/**
 * Builds the [McpJsonMapper] handed to every MCP transport of this plugin.
 *
 * ## Why not `McpJsonDefaults.getMapper()`
 *
 * `McpSchema.ResourceContents` is polymorphic and resolves its subtypes (`TextResourceContents`,
 * `BlobResourceContents`) by **class name**. Jackson loads those classes through its `TypeFactory`, which, unless a
 * class loader is bound to it, uses the *thread context class loader* of the thread decoding the message, then falls
 * back to its own class loader. The SDK decodes inbound messages on its own Reactor threads, whose context class
 * loader is the application one, and Jackson itself is provided by the application. `mcp-core` is bundled only inside
 * the PF4J plugin class loader, so neither can see `McpSchema$TextResourceContents` and any result carrying an
 * `EmbeddedResource` fails with `InvalidTypeIdException: Could not resolve type id ...: no such class found`.
 * Results made of text only keep working because `TextContent` is resolved by its `type` name, without loading a class.
 *
 * The mapper built here is the SDK default configuration (a plain [ObjectMapper] that ignores unknown properties)
 * with its `TypeFactory` bound to the class loader that defined [McpSchema], i.e. the plugin class loader. The thread
 * context class loader of the Reactor threads is deliberately left alone.
 *
 * ## Why not `McpJsonDefaults.getSchemaValidator()`
 *
 * `McpClient.build()` falls back to it when no validator is given. It finds the validator with `ServiceLoader.load`,
 * which also goes through the thread context class loader: the `META-INF/services` entry bundled in the plugin jar is
 * invisible from the application class loader, and the client fails with `ServiceConfigurationError: No
 * JsonSchemaValidatorSupplier available`. The validator is therefore built here and given to every client.
 */

internal object McpJsonMapperFactory {
    /** Shared instance: an [ObjectMapper] is thread-safe once configured. */
    val mapper: McpJsonMapper by lazy { JacksonMcpJsonMapper(createObjectMapper()) }

    /** Shared instance: the validator caches compiled schemas and is thread-safe. */
    val schemaValidator: JsonSchemaValidator by lazy { DefaultJsonSchemaValidator(createObjectMapper()) }

    /** Builds a new [JsonMapper] whose class resolution is bound to the class loader of the MCP SDK classes. */
    fun createObjectMapper(): JsonMapper =
        JsonMapper
            .builder()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .typeFactory(
                TypeFactory
                    .createDefaultInstance()
                    .withClassLoader(McpSchema::class.java.classLoader),
            ).build()
}
