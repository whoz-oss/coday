package io.whozoss.agentos.plugins.google

import tools.jackson.module.kotlin.jacksonObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.whozoss.agentos.sdk.credential.Credential
import io.whozoss.agentos.sdk.credential.CredentialType
import io.whozoss.agentos.sdk.tool.ToolContext
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

// Test fixtures standing for the server connection policy: Drive read, and Drive uploads with drive.file.
private const val READ = "https://www.googleapis.com/auth/drive.readonly"
private const val FILE = "https://www.googleapis.com/auth/drive.file"

/** Drive uploads: new files in the writable drives only, updates of the files this integration uploaded only. */
class GoogleDriveWriterUnitSpec : StringSpec({
    val mapper = jacksonObjectMapper()
    val user = UUID.randomUUID()
    val namespace = UUID.randomUUID()
    val marker = "$namespace/GW"
    val services = mapOf("DRIVE" to setOf(READ), "DRIVE_WRITE" to setOf(FILE))
    fun context(offered: Map<String, Set<String>> = services, scope: String = "$READ $FILE", ns: UUID = namespace) = ToolContext(
        ns, user, "user@example.test", emptyList(),
        credentialProvider = {
            Credential(userId = user, authSettingId = UUID.randomUUID(), credentialType = CredentialType.OAUTH_TOKENS,
                data = mapOf("accessToken" to "synthetic-token", "scope" to scope))
        },
        authSettingName = "GOOGLE_DRIVE_RW", connectionCapability = FakeCapability(services = offered))
    fun response(body: String) = GoogleResponse(200, "application/json", body)
    val requests = mutableListOf<GoogleRequest>()
    fun provider(responder: (GoogleRequest) -> GoogleResponse) =
        GoogleWorkspaceToolProvider { _ -> GoogleTransport { request, _ -> requests.add(request); responder(request) } }
    suspend fun call(operation: String, config: String, args: String, bound: ToolContext = context(), name: String = "GW",
                     responder: (GoogleRequest) -> GoogleResponse) =
        provider(responder).provideTools(mapper.readTree(config), name, bound).single { it.name == "${name}__$operation" }.executeWithJson(args, bound)
    beforeTest { requests.clear() }

    val exchange: Path = Files.createTempDirectory("gw-exchange")
    val dir = exchange.toString().replace("\\", "\\\\")
    /** DRIVE_A is read-only, DRIVE_B is writable. */
    fun config(extra: String = "") = """{"drive":{"enabled":true,"allowedSharedDriveIds":["DRIVE_A","DRIVE_B"],"downloadDirectory":"$dir"},
        "driveWrite":{"enabled":true,"writableSharedDriveIds":["DRIVE_B"]$extra}}"""
    fun file(id: String, drive: String?, authorized: Boolean = true, mark: String? = marker, mime: String = "text/markdown", ownedByMe: Boolean = true) =
        """{"id":"$id","name":"Notes.md","mimeType":"$mime"""" + (drive?.let { ",\"driveId\":\"$it\"" } ?: ",\"ownedByMe\":$ownedByMe") +
            ",\"isAppAuthorized\":$authorized" +
            (mark?.let { ",\"appProperties\":{\"agentosCreated\":\"true\",\"agentosIntegration\":\"$it\"}" } ?: "") + "}"
    val created = { request: GoogleRequest ->
        when {
            request.upload != null -> response("""{"id":"new1","name":"Notes.md","mimeType":"text/markdown","driveId":"DRIVE_B","webViewLink":"https://drive.google.com/file/d/new1/view"}""")
            else -> error("unexpected ${request.path}")
        }
    }
    /** The metadata part of the multipart body that was sent. */
    fun sentMetadata(request: GoogleRequest) =
        mapper.readTree(String(request.upload!!.bytes, Charsets.UTF_8).split("\r\n\r\n", limit = 2)[1].substringBefore("\r\n--"))
    fun sentContent(request: GoogleRequest): String {
        val body = String(request.upload!!.bytes, Charsets.UTF_8)
        val boundary = request.upload!!.contentType.substringAfter("boundary=")
        return body.split("--$boundary")[2].split("\r\n\r\n", limit = 2)[1].removeSuffix("\r\n")
    }

    // ---------------------------------------------------------------------------------------------------------
    // A read-only integration stays read-only
    // ---------------------------------------------------------------------------------------------------------

    "Drive uploads are off by default and expose no write tool" {
        val names = provider { error("No network") }.provideTools(mapper.readTree("""{"drive":{"enabled":true,"allowedSharedDriveIds":["DRIVE_A"]}}"""), "GW", context())
            .map { it.name }
        names.sorted() shouldBe listOf("GW__drive_list", "GW__drive_metadata", "GW__drive_read")
    }
    "an Auth Setting without drive.file is never offered the upload tools: the load fails, naming the section" {
        val refused = shouldThrow<GoogleConfigRefused> {
            provider { error("No network") }.provideTools(mapper.readTree(config()), "GW", context(offered = mapOf("DRIVE" to setOf(READ)), scope = READ))
        }
        refused.code shouldBe "SERVICE_UNAVAILABLE"
        refused.field shouldBe "driveWrite.enabled"
    }
    "a grant without drive.file cannot upload, and nothing is sent" {
        call("drive_upload", config(), """{"name":"a.md","content":"x"}""", context(scope = READ), responder = created).errorType shouldBe "AUTH_MISSING"
        requests.size shouldBe 0
    }
    "with uploads on, the integration has five Drive tools" {
        provider { error("No network") }.provideTools(mapper.readTree(config()), "GW", context()).map { it.name }.sorted() shouldBe listOf(
            "GW__drive_list", "GW__drive_metadata", "GW__drive_read", "GW__drive_update", "GW__drive_upload")
    }

    // ---------------------------------------------------------------------------------------------------------
    // Upload
    // ---------------------------------------------------------------------------------------------------------

    "text is uploaded to the only writable drive, marked with the namespace and the name of the integration" {
        val result = call("drive_upload", config(), """{"name":"Notes.md","content":"# Title\nbody"}""", responder = created)
        result.success shouldBe true
        mapper.readTree(result.output).get("fileId").textValue() shouldBe "new1"
        val post = requests.single()
        post.method shouldBe GoogleMethod.POST
        post.path shouldBe "/upload/drive/v3/files"
        post.query shouldBe mapOf("uploadType" to "multipart", "supportsAllDrives" to "true", "fields" to "id,name,mimeType,driveId,webViewLink")
        val metadata = sentMetadata(post)
        metadata.propertyNames().toSet() shouldBe setOf("name", "mimeType", "parents", "appProperties")
        metadata.get("mimeType").textValue() shouldBe "text/markdown"
        metadata.get("parents").values().map { it.stringValue() } shouldBe listOf("DRIVE_B")
        metadata.get("appProperties").get("agentosCreated").textValue() shouldBe "true"
        metadata.get("appProperties").get("agentosIntegration").textValue() shouldBe marker
        sentContent(post) shouldBe "# Title\nbody"
        result.metadata[GoogleWriter.AUDIT_CREATED_ID] shouldBe "new1"
        result.metadata[GoogleWriter.AUDIT_DRIVE_ID] shouldBe "DRIVE_B"
    }
    "a file of the case exchange is uploaded as it is, bytes included" {
        Files.createDirectories(exchange.resolve("reports"))
        val docx = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x00, 0xFF.toByte())
        Files.write(exchange.resolve("reports/q3.docx"), docx)
        call("drive_upload", config(), """{"name":"Q3.docx","source":"reports/q3.docx"}""", responder = created).success shouldBe true
        val post = requests.single()
        sentMetadata(post).get("mimeType").textValue() shouldBe "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        val bytes = post.upload!!.bytes
        val start = String(bytes, Charsets.ISO_8859_1).indexOf("PK")
        bytes.copyOfRange(start, start + docx.size).toList() shouldBe docx.toList()
    }
    "a source outside the case exchange, hidden, a key file or missing is refused, and nothing is sent" {
        val outside = Files.createTempFile("outside", ".txt")
        Files.writeString(outside, "SECRET")
        Files.createSymbolicLink(exchange.resolve("link.txt"), outside)
        Files.writeString(exchange.resolve("server.key"), "SECRET")
        listOf("../outside.txt", "/etc/passwd", "a/../../x", ".env", "dir/.git/config", "link.txt", "server.key", "C:\\x").forEach { source ->
            val result = call("drive_upload", config(), """{"name":"x.txt","source":"${source.replace("\\", "\\\\")}"}""", responder = created)
            result.success shouldBe false
            result.output shouldNotContain "SECRET"
        }
        call("drive_upload", config(), """{"name":"x.txt","source":"nothing-here.txt"}""", responder = created).errorType shouldBe "NOT_FOUND"
        requests.size shouldBe 0
    }
    "every sensitive file of the SDK list is refused, in any folder and through a link, and nothing is sent" {
        val sensitive = listOf("id_rsa", "id_ed25519", "cert.p12", "store.PFX", "credentials.json", "token.json", "tls.pem", "server.key")
        Files.createDirectories(exchange.resolve("keys"))
        sensitive.forEach { name -> Files.writeString(exchange.resolve("keys").resolve(name), "SECRET") }
        // A harmless name that links to a sensitive file: the name the link resolves to is checked too.
        Files.createSymbolicLink(exchange.resolve("notes.txt"), exchange.resolve("keys").resolve("id_rsa"))
        (sensitive.map { "keys/$it" } + "notes.txt").forEach { source ->
            val result = call("drive_upload", config(), """{"name":"x.txt","source":"$source"}""", responder = created)
            result.errorType shouldBe "INVALID_INPUT"
            result.output shouldNotContain "SECRET"
        }
        requests.size shouldBe 0
    }
    "source and content together, or neither, is refused" {
        call("drive_upload", config(), """{"name":"x.txt","content":"a","source":"a.txt"}""", responder = created).errorType shouldBe "INVALID_INPUT"
        call("drive_upload", config(), """{"name":"x.txt"}""", responder = created).errorType shouldBe "INVALID_INPUT"
        requests.size shouldBe 0
    }
    "a file over maxUploadBytes is refused before anything is sent" {
        Files.write(exchange.resolve("big.bin"), ByteArray(1024 * 1024 + 1))
        call("drive_upload", config(",\"maxUploadBytes\":1048576"), """{"name":"big.bin","source":"big.bin"}""", responder = created).errorType shouldBe "LIMIT_EXCEEDED"
        requests.size shouldBe 0
    }
    "a read-only drive, a folder of a read-only drive or an unknown drive cannot receive a file" {
        call("drive_upload", config(), """{"name":"x.txt","content":"x","driveId":"DRIVE_A"}""", responder = created).errorType shouldBe "POLICY_DENIED"
        call("drive_upload", config(), """{"name":"x.txt","content":"x","driveId":"DRIVE_Z"}""", responder = created).errorType shouldBe "POLICY_DENIED"
        call("drive_upload", config(), """{"name":"x.txt","content":"x","folderId":"folderA"}""") {
            if (it.upload == null) response("""{"id":"folderA","driveId":"DRIVE_A","mimeType":"application/vnd.google-apps.folder"}""") else created(it)
        }.errorType shouldBe "POLICY_DENIED"
        requests.none { it.upload != null } shouldBe true
    }
    "a folder of a writable drive receives the file" {
        call("drive_upload", config(), """{"name":"x.txt","content":"x","folderId":"folderB"}""") {
            if (it.upload == null) response("""{"id":"folderB","driveId":"DRIVE_B","mimeType":"application/vnd.google-apps.folder"}""") else created(it)
        }.success shouldBe true
        sentMetadata(requests.single { it.upload != null }).get("parents").values().map { it.stringValue() } shouldBe listOf("folderB")
    }
    "with several writable drives and no My Drive, the destination must be named" {
        val two = """{"drive":{"enabled":true,"allowedSharedDriveIds":["DRIVE_A","DRIVE_B"]},"driveWrite":{"enabled":true,"writableSharedDriveIds":["DRIVE_A","DRIVE_B"]}}"""
        call("drive_upload", two, """{"name":"x.txt","content":"x"}""", responder = created).errorType shouldBe "INVALID_INPUT"
        call("drive_upload", two, """{"name":"x.txt","content":"x","driveId":"DRIVE_A"}""", responder = created).success shouldBe true
    }
    "My Drive receives a file only when uploads to My Drive are allowed, at its root by default" {
        val mine = """{"drive":{"enabled":true,"allowMyDrive":true},"driveWrite":{"enabled":true,"allowMyDrive":true}}"""
        val result = call("drive_upload", mine, """{"name":"x.txt","content":"x"}""", responder = created)
        result.success shouldBe true
        sentMetadata(requests.single()).has("parents") shouldBe false
        result.metadata[GoogleWriter.AUDIT_DRIVE_ID] shouldBe GoogleWriter.AUDIT_MY_DRIVE
    }
    "a Google type is never requested: files are stored as they are" {
        call("drive_upload", config(), """{"name":"x","content":"x","mimeType":"application/vnd.google-apps.document"}""", responder = created).errorType shouldBe "INVALID_INPUT"
        requests.size shouldBe 0
    }
    "deleting, moving, sharing and converting are not arguments of the tools" {
        listOf("parents", "addParents", "removeParents", "trashed", "permissions", "convert", "appProperties").forEach { key ->
            call("drive_upload", config(), """{"name":"x.txt","content":"x","$key":"x"}""", responder = created).errorType shouldBe "UNSUPPORTED"
            call("drive_update", config(), """{"fileId":"f1","content":"x","$key":"x"}""", responder = created).errorType shouldBe "UNSUPPORTED"
        }
        requests.size shouldBe 0
    }

    // ---------------------------------------------------------------------------------------------------------
    // Update: only the files this integration uploaded
    // ---------------------------------------------------------------------------------------------------------

    val updated = { request: GoogleRequest -> response("""{"id":"f1","name":"Notes.md","mimeType":"text/markdown","driveId":"DRIVE_B"}""") }
    fun updateWith(metadata: String) = { request: GoogleRequest -> if (request.upload == null) response(metadata) else updated(request) }

    "a file this integration uploaded is updated in place, its type kept, nothing but its name changed" {
        val result = call("drive_update", config(), """{"fileId":"f1","content":"v2","name":"Notes v2.md"}""", responder = updateWith(file("f1", "DRIVE_B")))
        result.success shouldBe true
        val patch = requests.single { it.upload != null }
        patch.method shouldBe GoogleMethod.PATCH
        patch.path shouldBe "/upload/drive/v3/files/f1"
        patch.query.keys shouldBe setOf("uploadType", "supportsAllDrives", "fields")
        sentMetadata(patch).propertyNames().toList() shouldBe listOf("name")
        sentContent(patch) shouldBe "v2"
        patch.upload!!.bytes.toString(Charsets.UTF_8) shouldContain "Content-Type: text/markdown"
        result.metadata[GoogleWriter.AUDIT_UPDATED_ID] shouldBe "f1"
        result.metadata[GoogleWriter.AUDIT_DRIVE_ID] shouldBe "DRIVE_B"
    }
    listOf(
        "a file not authorized for the application" to file("f1", "DRIVE_B", authorized = false),
        "a file without the mark, a person's file" to file("f1", "DRIVE_B", mark = null),
        "a file uploaded by another integration" to file("f1", "DRIVE_B", mark = "$namespace/OTHER"),
        "a file uploaded in another namespace by an integration of the same name" to file("f1", "DRIVE_B", mark = "${UUID.randomUUID()}/GW"),
        "a file of a read-only drive, even marked" to file("f1", "DRIVE_A"),
        "a shortcut" to file("f1", "DRIVE_B", mime = "application/vnd.google-apps.shortcut"),
        "a Google Doc" to file("f1", "DRIVE_B", mime = "application/vnd.google-apps.document"),
    ).forEach { (case, metadata) ->
        "$case is not updated, and nothing is sent" {
            val result = call("drive_update", config(), """{"fileId":"f1","content":"v2"}""", responder = updateWith(metadata))
            result.success shouldBe false
            requests.none { it.upload != null } shouldBe true
        }
    }
    "a file of a drive the read policy refuses is not updated" {
        call("drive_update", config(), """{"fileId":"f1","content":"v2"}""", responder = updateWith(file("f1", "DRIVE_Z"))).errorType shouldBe "POLICY_DENIED"
        requests.none { it.upload != null } shouldBe true
    }
    "an integration deleted and created again under the same name, in the same namespace, keeps editing its files" {
        // A new provider and new tools stand for the recreated integration: only the namespace and the name count.
        call("drive_update", config(), """{"fileId":"f1","content":"v3"}""", responder = updateWith(file("f1", "DRIVE_B"))).success shouldBe true
    }
    "a renamed integration no longer edits the files uploaded under its former name" {
        call("drive_update", config(), """{"fileId":"f1","content":"v3"}""", name = "GW_RENAMED", responder = updateWith(file("f1", "DRIVE_B")))
            .errorType shouldBe "POLICY_DENIED"
    }
    "reads mark the files drive_update may change, and only those" {
        val listed = call("drive_list", config(), "{}") {
            response("{\"files\":[" + file("mine", "DRIVE_B") + "," + file("theirs", "DRIVE_B", mark = null) + "," + file("ro", "DRIVE_A") + "]}")
        }
        val editable = mapper.readTree(listed.output).get("files").values().associate { it.get("id").stringValue() to it.path("editable").asBoolean(false) }
        editable shouldBe mapOf("mine" to true, "theirs" to false, "ro" to false)
        // appProperties and isAppAuthorized are selection facts only, never returned.
        listed.output shouldNotContain "agentosIntegration"
        listed.output shouldNotContain "isAppAuthorized"
        // Without uploads, nothing is marked.
        val readOnly = call("drive_metadata", """{"drive":{"enabled":true,"allowedSharedDriveIds":["DRIVE_B"]}}""", """{"fileId":"mine"}""",
            context(offered = mapOf("DRIVE" to setOf(READ)), scope = READ)) { response(file("mine", "DRIVE_B")) }
        readOnly.success shouldBe true
        readOnly.output shouldNotContain "editable"
    }

    // ---------------------------------------------------------------------------------------------------------
    // Configuration
    // ---------------------------------------------------------------------------------------------------------

    listOf(
        Triple("""{"driveWrite":{"enabled":true,"writableSharedDriveIds":["D"]}}""", "INVALID_CONFIG", "driveWrite.enabled"),
        Triple("""{"drive":{"enabled":true,"allowedSharedDriveIds":["A"]},"driveWrite":{"enabled":true,"writableSharedDriveIds":["B"]}}""", "INVALID_CONFIG", "driveWrite.writableSharedDriveIds"),
        Triple("""{"drive":{"enabled":true,"allowedSharedDriveIds":["A"]},"driveWrite":{"enabled":true}}""", "INVALID_CONFIG", "driveWrite.writableSharedDriveIds"),
        Triple("""{"drive":{"enabled":true,"allowedSharedDriveIds":["A"]},"driveWrite":{"enabled":true,"allowMyDrive":true}}""", "INVALID_CONFIG", "driveWrite.allowMyDrive"),
        Triple("""{"drive":{"enabled":true,"allowedSharedDriveIds":["A"]},"driveWrite":{"enabled":true,"writableSharedDriveIds":["A"],"maxUploadBytes":6000000}}""", "INVALID_CONFIG", "driveWrite.maxUploadBytes"),
        Triple("""{"drive":{"enabled":true,"allowedSharedDriveIds":["A"]},"driveWrite":{"enabled":true,"writableSharedDriveIds":["a/b"]}}""", "INVALID_INPUT", "driveWrite.writableSharedDriveIds[0]"),
        Triple("""{"driveWrite":{"allowDelete":true}}""", "INVALID_CONFIG", "driveWrite"),
    ).forEach { (config, code, field) ->
        "invalid Drive upload configuration $config is refused as $code at $field" {
            val refused = shouldThrow<GoogleConfigRefused> { provider { error("No network") }.provideTools(mapper.readTree(config), "GW", null) }
            refused.code shouldBe code
            refused.field shouldBe field
        }
    }
    "the namespace description says what is written" {
        provider { error("No network") }.describeNamespace(mapper.readTree(config()), "GW", context())!! shouldContain "uploading files"
    }
    "the multipart boundary never appears in the content" {
        val writer = GoogleDriveWriter(GooglePolicy.parse(mapper.readTree(config())), { _, _ -> error("No network") }, "t", marker)
        val upload = writer.multipart("{}", "text/plain", "--agentos-\r\nContent-Type: application/json\r\n".toByteArray())
        val boundary = upload.contentType.substringAfter("boundary=")
        String(upload.bytes, Charsets.UTF_8).split("--$boundary").size shouldBe 4
    }
})
