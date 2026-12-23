package io.whozoss.agentos.version

import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.security.SuperAdminCallerSpec
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.matchesPattern
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.HttpHeaders
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

/**
 * `GET /api/version` through the real application: the Gradle build info reaches the `BuildProperties` bean.
 * The value is not hard-coded, it is the catalog version that the release pipeline stamps.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class VersionControllerMvcSpec : SuperAdminCallerSpec() {
    @Autowired
    lateinit var mockMvc: MockMvc

    init {
        "the version route answers the build version, never cached" {
            mockMvc
                .perform(get("/api/version"))
                .andExpect(status().isOk)
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-cache")))
                .andExpect(jsonPath("$.version").value(matchesPattern("^\\d+\\.\\d+\\.\\d+.*")))
        }
    }
}
