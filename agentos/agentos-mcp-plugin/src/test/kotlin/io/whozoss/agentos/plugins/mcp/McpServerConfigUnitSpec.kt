package io.whozoss.agentos.plugins.mcp

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.security.MessageDigest

class McpServerConfigUnitSpec :
    StringSpec({

        // ----- toString -----

        "toString shows the shape of a stdio config and none of its secrets" {
            val config =
                McpServerConfig(
                    command = "docker",
                    args = listOf("run", "-e", "TOKEN=arg-secret-value"),
                    env = mapOf("B_KEY" to "env-secret-b", "A_KEY" to "env-secret-a"),
                    cwd = "/work",
                )

            val text = config.toString()

            text shouldContain "command=docker"
            text shouldContain "args=<3>"
            text shouldContain "env=[A_KEY, B_KEY]"
            // the working directory is a path (OS user name): presence only
            text shouldContain "cwd=<set>"
            text shouldNotContain "/work"
            text shouldNotContain "arg-secret-value"
            text shouldNotContain "env-secret"
            text shouldNotContain "TOKEN="
        }

        "toString hides the authToken and the credentials of the url" {
            val config =
                McpServerConfig(
                    url = "https://user:pass@mcp.example.com:8443/v1/mcp?api_key=query-secret#frag-secret",
                    authToken = "static-bearer-secret",
                )

            val text = config.toString()

            text shouldContain "authToken=***"
            text shouldContain "url=https://mcp.example.com:8443/xx/xxx?xxx_xxx=xxxxx-xxxxxx#xxxx-xxxxxx"
            text shouldNotContain "/v1/mcp"
            text shouldNotContain "static-bearer-secret"
            text shouldNotContain "user:pass"
            text shouldNotContain "query-secret"
            text shouldNotContain "frag-secret"
        }

        "toString says authToken=null when none is set" {
            McpServerConfig(url = "https://mcp.example.com").toString() shouldContain "authToken=null"
        }

        // ----- label -----

        "label of a stdio config is the file name of the command, its directory and args left out" {
            McpServerConfig(command = "npx", args = listOf("-y", "secret-arg")).label shouldBe "npx"
            McpServerConfig(command = "/Users/jane.doe/.nvm/bin/npx").label shouldBe "npx"
            McpServerConfig(command = "C:\\Users\\jane.doe\\bin\\npx.cmd").label shouldBe "npx.cmd"
        }

        "toString shows the file name of the command and the presence of the working directory, never a path" {
            val text = McpServerConfig(command = "/Users/jane.doe/bin/server", cwd = "/Users/jane.doe/work").toString()

            text shouldContain "command=server"
            text shouldContain "cwd=<set>"
            text shouldNotContain "jane.doe"
            McpServerConfig(command = "docker").toString() shouldContain "cwd=null"
        }

        "label of an http config is scheme, host and port, then the masked path" {
            McpServerConfig(url = "https://mcp.atlassian.com/v1/mcp").label shouldBe "https://mcp.atlassian.com/xx/xxx"
            McpServerConfig(url = "http://mcp.example.com:3000").label shouldBe "http://mcp.example.com:3000"
        }

        "label masks the path, query and fragment and drops the userinfo" {
            val label =
                McpServerConfig(url = "https://user:pass@mcp.example.com/tenant-42/mcp?token=query-secret&x=1#frag-secret").label

            label shouldBe "https://mcp.example.com/xxxxxx-xx/xxx?xxxxx=xxxxx-xxxxxx&x=x#xxxx-xxxxxx"
            label shouldNotContain "pass"
            label shouldNotContain "secret"
        }

        "label of an unparseable url is a constant that echoes nothing of the input" {
            val label = McpServerConfig(url = "https://exa mple.com/?token=bad-secret").label

            label shouldBe "(invalid url)"
        }

        "label of a url without scheme or host is the same constant" {
            McpServerConfig(url = "/just/a/path?token=bad-secret").label shouldBe "(invalid url)"
            McpServerConfig(url = "mailto:someone@example.com").label shouldBe "(invalid url)"
        }

        "label of a config with neither command nor url" {
            McpServerConfig().label shouldBe "(unconfigured)"
        }

        // ----- configHash is not derived from toString -----

        "configHash still tells apart configs that toString prints alike" {
            // toString shows only the arg count and the env keys: two configs differing by values print the same
            val a = McpServerConfig(command = "docker", args = listOf("run", "a"), env = mapOf("K" to "1"))
            val b = McpServerConfig(command = "docker", args = listOf("run", "b"), env = mapOf("K" to "2"))

            a.toString() shouldBe b.toString()
            (a.configHash() == b.configHash()) shouldBe false
        }

        "configHash tells apart urls that differ only by their query, and authTokens, though toString hides both" {
            val a = McpServerConfig(url = "https://mcp.example.com/mcp?tenant=a", authToken = "token-a")
            val b = McpServerConfig(url = "https://mcp.example.com/mcp?tenant=b", authToken = "token-b")

            a.toString() shouldBe b.toString()
            (a.configHash() == b.configHash()) shouldBe false
        }

        "configHash is computed from the fields explicitly: it equals the digest of the documented field list" {
            val config = McpServerConfig(command = "docker", args = listOf("run"), env = mapOf("K" to "v"))

            // stdio|command|args...|env key=value (sorted)|cwd?|timeoutSeconds|toolCallTimeoutSeconds
            val expected =
                MessageDigest
                    .getInstance("SHA-256")
                    .digest("stdio|docker|run|K=v|30|60".toByteArray())
                    .joinToString("") { "%02x".format(it) }

            // a change here would orphan the pooled connections of a running instance, and shows toString leaked in
            config.configHash() shouldBe expected
        }
    })
