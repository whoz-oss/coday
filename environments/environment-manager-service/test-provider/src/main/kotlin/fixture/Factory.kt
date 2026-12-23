package fixture

import io.whozoss.environments.*
import org.pf4j.Extension
import org.pf4j.Plugin
import java.net.URI
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

class FixturePlugin : Plugin()

@Extension
class Factory : EnvironmentProviderFactory {
    override fun create(context: ProviderContext, options: Map<String, String>) = object : EnvironmentProvider {
        private val running = ConcurrentHashMap.newKeySet<EnvironmentKey>()
        override fun runningKeys() = running.toSet()
        override fun ensureRunning(key: EnvironmentKey) {
            require(key.installation == context.installation && key.profile in context.catalogue)
            running.add(key)
        }
        override fun stopKeepingVolume(key: EnvironmentKey, grace: Duration) { running.remove(key) }
        override fun resolve(key: EnvironmentKey): URI = URI("http://${key.resource()}.invalid")
        override fun read(key: EnvironmentKey, definition: EnvironmentDefinition) = if (key in running) "{}" else null
    }
}
