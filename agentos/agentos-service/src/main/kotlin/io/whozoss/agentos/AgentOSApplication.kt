package io.whozoss.agentos

import io.whozoss.agentos.agent.AgentConfigProperties
import io.whozoss.agentos.caseFlow.CaseConfigProperties
import io.whozoss.agentos.casePlugin.CasePluginConfigProperties
import io.whozoss.agentos.chat.AiProviderErrorProperties
import io.whozoss.agentos.chat.AiProviderProperties
import io.whozoss.agentos.chat.AnthropicProperties
import io.whozoss.agentos.chat.RequestyPromptCacheProperties
import io.whozoss.agentos.codayAgent.CodayAgentProperties
import io.whozoss.agentos.searcherAgent.SearcherAgentProperties
import io.whozoss.agentos.config.LimitsConfigProperties
import io.whozoss.agentos.configAgent.ConfigAgentProperties
import io.whozoss.agentos.config.PersistenceConfigProperties
import io.whozoss.agentos.config.UsageConfigProperties
import io.whozoss.agentos.exchange.ExchangeStorageConfigProperties
import io.whozoss.agentos.exchange.ExchangeToolsConfigProperties
import io.whozoss.agentos.git.core.GitExecutionProperties
import io.whozoss.agentos.integrationConfig.IntegrationsProperties
import io.whozoss.agentos.memory.MemoryConfigProperties
import io.whozoss.agentos.chatbridge.ChatBridgeProperties
import io.whozoss.agentos.prompt.PromptBatchTranslationProperties
import io.whozoss.agentos.prompt.PromptTranslationCacheProperties
import io.whozoss.agentos.queryUser.QueryUserConfigProperties
import io.whozoss.agentos.retention.RetentionConfigProperties
import io.whozoss.agentos.scheduledPrompt.SchedulerProperties
import io.whozoss.agentos.service.config.AgentOsPluginsConfigProperties
import io.whozoss.agentos.user.PersonalNamespaceProperties
import io.whozoss.agentos.userGroup.UserGroupToolConfigProperties
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.runApplication
import org.springframework.scheduling.annotation.EnableScheduling

/**
 * Main Spring Boot application for Agent OS.
 */
@SpringBootApplication(
    exclude = [
        org.springframework.ai.model.google.genai.autoconfigure.chat.GoogleGenAiChatAutoConfiguration::class,
    ],
)
@EnableScheduling
@EnableConfigurationProperties(
    AgentConfigProperties::class,
    AiProviderErrorProperties::class,
    AiProviderProperties::class,
    AnthropicProperties::class,
    RequestyPromptCacheProperties::class,
    CaseConfigProperties::class,
    CasePluginConfigProperties::class,
    CodayAgentProperties::class,
    SearcherAgentProperties::class,
    PersonalNamespaceProperties::class,
    AgentOsPluginsConfigProperties::class,
    PersistenceConfigProperties::class,
    LimitsConfigProperties::class,
    MemoryConfigProperties::class,
    UsageConfigProperties::class,
    ExchangeStorageConfigProperties::class,
    ExchangeToolsConfigProperties::class,
    GitExecutionProperties::class,
    IntegrationsProperties::class,
    PromptBatchTranslationProperties::class,
    PromptTranslationCacheProperties::class,
    QueryUserConfigProperties::class,
    UserGroupToolConfigProperties::class,
    SchedulerProperties::class,
    ChatBridgeProperties::class,
    ConfigAgentProperties::class,
    RetentionConfigProperties::class,
)
class AgentOSApplication

fun main(args: Array<String>) {
    forceLogback()
    runApplication<AgentOSApplication>(*args)
}

/**
 * Forces SLF4J to bind to Logback before any logging initialisation occurs.
 *
 * Neo4j 2026.x ships org.neo4j:neo4j-slf4j-provider which registers
 * SLF4JLogBridge as an SLF4J 2.0 service provider. When it wins the
 * ServiceLoader race over Logback, Spring Boot's LogbackLoggingSystem fails:
 *   "LoggerFactory is not a Logback LoggerContext"
 *
 * Must be called before [runApplication] — Spring Boot initialises logging
 * during context startup and the system property must be set before that point.
 */
private fun forceLogback() {
    System.setProperty("slf4j.provider", "ch.qos.logback.classic.spi.LogbackServiceProvider")
}
