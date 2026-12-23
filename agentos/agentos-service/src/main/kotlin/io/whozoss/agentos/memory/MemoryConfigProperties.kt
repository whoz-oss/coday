package io.whozoss.agentos.memory

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * Settings of the namespace and project memories: the `MEMORY.md` file at the root of the files of a namespace and of a
 * project, created with their owner and put in the context of the agents that run in it.
 *
 * Bound from the `agentos.memory` prefix in application.yml. Override with environment variables:
 * - AGENTOS_MEMORY_MAX_CHARS
 * - AGENTOS_MEMORY_PROVISION_FILES
 */
@ConfigurationProperties(prefix = "agentos.memory")
data class MemoryConfigProperties(
    /**
     * Most characters of one memory that go in the context of a run. A longer memory is cut, and the agent is told to
     * read the file for the rest. Bounds the cost of a memory that grew large.
     */
    val maxChars: Int = 20_000,
    /**
     * Whether an empty `MEMORY.md` is created with every new namespace and project, and for the existing ones at
     * startup ([MemoryFileBackfill]). Off writes nothing: a memory that exists is still read.
     */
    val provisionFiles: Boolean = true,
)
