package io.whozoss.agentos.plugins.kotlin

import mu.KLogging
import org.pf4j.Plugin

/**
 * PF4J lifecycle entry point of the Kotlin plugin (`Plugin-Class` of the jar manifest).
 *
 * It releases the connections to the language servers and the worker threads when the plugin stops: the servers
 * themselves are shared and stop on their own idle timeout. While the plugin runs it also holds a JVM shutdown hook
 * that hangs up from the servers when the service itself stops without stopping its plugins; the hook is removed on
 * [stop], since a registered hook keeps the class loader of the plugin reachable and leaks it on a stop or reload.
 * The tools are contributed by [KotlinToolProvider], discovered as a PF4J extension.
 */
class KotlinPlugin : Plugin() {
    /** The hook registered by [start], null when none is. */
    @Volatile
    internal var shutdownHook: Thread? = null
        private set

    /** Called by PF4J when the plugin is started. */
    override fun start() {
        registerShutdownHook()
        logger.info { "Kotlin Plugin started!" }
    }

    /** Called by PF4J when the plugin is stopped. */
    override fun stop() {
        unregisterShutdownHook()
        LspConnectionPool.SHARED.closeAll()
        KotlinLspWorkers.shutdown()
        logger.info { "Kotlin Plugin stopped!" }
    }

    /** Registers the hook that hangs up from the servers when the JVM stops; does nothing when it is already registered. */
    @Synchronized
    internal fun registerShutdownHook() {
        if (shutdownHook == null) {
            val hook = Thread({ LspConnectionPool.SHARED.closeAll() }, "kotlin-lsp-shutdown")
            try {
                Runtime.getRuntime().addShutdownHook(hook)
                shutdownHook = hook
            } catch (_: IllegalStateException) {
                logger.debug { "JVM already shutting down, no Kotlin LSP shutdown hook registered" }
            }
        }
    }

    /** Removes the hook of [registerShutdownHook]; the JVM may already be shutting down, which is not an error. */
    @Synchronized
    internal fun unregisterShutdownHook() {
        shutdownHook?.let { hook ->
            try {
                Runtime.getRuntime().removeShutdownHook(hook)
            } catch (_: IllegalStateException) {
                logger.debug { "JVM already shutting down, Kotlin LSP shutdown hook left to run" }
            }
        }
        shutdownHook = null
    }

    companion object : KLogging()
}
