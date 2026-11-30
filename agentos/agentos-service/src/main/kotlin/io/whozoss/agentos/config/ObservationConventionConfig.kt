package io.whozoss.agentos.config

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import org.springframework.http.server.observation.DefaultServerRequestObservationConvention
import org.springframework.http.server.observation.ServerRequestObservationConvention

/**
 * Disambiguates the [ServerRequestObservationConvention] injected by WebMvcObservationAutoConfiguration.
 *
 * Spring Boot 4.1 registers two of them when opentelemetry-api is on the classpath:
 * micrometerServerRequestObservationConvention and openTelemetryServerRequestObservationConvention.
 * opentelemetry-api reaches the classpath transitively (spring-ai-anthropic -> anthropic-java-core),
 * and webMvcObservationFilter expects a single bean, so startup fails with an
 * UnsatisfiedDependencyException.
 *
 * This primary bean keeps the historical Micrometer (Spring default) convention, so metric and span
 * names do not change.
 */
@Configuration(proxyBeanMethods = false)
class ObservationConventionConfig {
    @Bean
    @Primary
    fun primaryServerRequestObservationConvention(): ServerRequestObservationConvention = DefaultServerRequestObservationConvention()
}
