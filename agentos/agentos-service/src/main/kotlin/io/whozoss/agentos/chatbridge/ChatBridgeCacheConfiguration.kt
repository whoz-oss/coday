package io.whozoss.agentos.chatbridge

import com.github.benmanes.caffeine.cache.Caffeine
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.cache.CacheManager
import org.springframework.cache.caffeine.CaffeineCacheManager
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * The [CacheManager] holding the cache the chat bridge uses (only while the bridge is enabled) to drop an event it already accepted.
 *
 * Declared as a bean so that caches are sized, observed and emptied in one place: `cacheManager.getCache(name)?.clear()`.
 * Time comes from [Clock] so that tests can move it.
 */
@Configuration
@ConditionalOnProperty(prefix = "agentos.chat-bridge", name = ["enabled"], havingValue = "true")
class ChatBridgeCacheConfiguration {
    @Bean
    @ConditionalOnMissingBean(CacheManager::class)
    fun cacheManager(
        properties: ChatBridgeProperties,
        clock: Clock,
    ): CacheManager = cacheManagerOf(properties, clock)

    companion object {
        const val DEDUP_CACHE = "chatBridgeEventIds"

        /** Also used by tests that build the processor without a Spring context. */
        fun cacheManagerOf(
            properties: ChatBridgeProperties,
            clock: Clock,
        ): CacheManager =
            CaffeineCacheManager().apply {
                registerCustomCache(
                    DEDUP_CACHE,
                    Caffeine
                        .newBuilder()
                        .maximumSize(properties.dedupMaxEntries.toLong())
                        .expireAfterWrite(Duration.ofMinutes(properties.dedupTtlMinutes))
                        .ticker { TimeUnit.MILLISECONDS.toNanos(clock.millis()) }
                        .recordStats()
                        .build(),
                )
            }
    }
}
