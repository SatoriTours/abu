package local.abu

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import local.abu.data.ModelConfigClient
import local.abu.data.ModelConfigEntry
import local.abu.data.ModelConfigError
import local.abu.data.ModelConfigProvider
import local.abu.data.modelConfigInputError
import local.abu.ui.model.ModelConfigEditor
import kotlin.test.*

class ModelConfigEditorTest {
    private val token = "synthetic-session-for-tests"
    private val origin = "https://abu.example.test"
    private val initial = """{"baseUrl":"","model":"","keyConfigured":false,"revision":"initial","catalog":[],"providers":[]}"""
    private val configured = """{"baseUrl":"https://provider.example.test/v1","model":"default-model","keyConfigured":true,"revision":"updated","catalog":[{"id":"vision","name":"读图","model":"vision-model","vision":true}],"providers":[]}"""

    @Test
    fun permissionsAndOldServersNeverEnableSaving() = runTest {
        val statuses = listOf(
            HttpStatusCode.Forbidden to ModelConfigError.FORBIDDEN,
            HttpStatusCode.NotFound to ModelConfigError.UNSUPPORTED,
            HttpStatusCode.MethodNotAllowed to ModelConfigError.UNSUPPORTED,
            HttpStatusCode.Unauthorized to ModelConfigError.UNAUTHORIZED,
        )
        for ((status, expected) in statuses) {
            var signedOut = false
            HttpClient(MockEngine { respond("{}", status) }) { followRedirects = false }.use { http ->
                val editor = ModelConfigEditor(ModelConfigClient(http, origin), token, { true }) { signedOut = true }
                assertFalse(editor.load())
                assertNull(editor.config)
                assertEquals(expected, editor.error)
                assertEquals(status == HttpStatusCode.Unauthorized, signedOut)
            }
        }
    }

    @Test
    fun savesTheFullCatalogToAbuAndRetainsTheSecretWhenTheAddressMatches() = runTest {
        val keys = mutableListOf<String>()
        HttpClient(MockEngine { request ->
            assertEquals("abu.example.test", request.url.host)
            assertEquals("/api/admin/model-config", request.url.encodedPath)
            assertEquals("Bearer $token", request.headers[HttpHeaders.Authorization])
            if (request.method == HttpMethod.Get) respond(initial) else {
                assertEquals(HttpMethod.Put, request.method)
                val body = Json.parseToJsonElement((request.body as TextContent).text).jsonObject
                assertEquals("https://provider.example.test/v1", body.getValue("baseUrl").jsonPrimitive.content)
                assertEquals("vision", body.getValue("catalog").jsonArray.single().jsonObject.getValue("id").jsonPrimitive.content)
                assertEquals(if (keys.isEmpty()) "initial" else "updated", body.getValue("revision").jsonPrimitive.content)
                keys += body.getValue("apiKey").jsonPrimitive.content
                respond(configured)
            }
        }) { followRedirects = false }.use { http ->
            val editor = ModelConfigEditor(ModelConfigClient(http, origin), token, { true }) {}
            assertTrue(editor.load())
            val original = assertNotNull(editor.config)
            assertEquals("", original.baseUrl)
            assertEquals("", original.model)
            assertFalse(original.keyConfigured)
            assertTrue(original.providers.isEmpty())
            val edit = original.copy(baseUrl = "https://provider.example.test/v1", model = "default-model",
                catalog = listOf(ModelConfigEntry("vision", "读图", "vision-model", true)))
            assertFalse(editor.save(edit, ""))
            assertEquals(ModelConfigError.KEY_REQUIRED, editor.error)
            assertTrue(keys.isEmpty())
            assertTrue(editor.save(edit, "synthetic-upstream-key"))
            val first = assertNotNull(editor.config)
            assertEquals(ModelConfigError.KEY_REQUIRED, modelConfigInputError(first, first.copy(baseUrl = "https://other.example.test/v1"), ""))
            assertEquals(ModelConfigError.INVALID, modelConfigInputError(first, first.copy(catalog = first.catalog + first.catalog), ""))
            assertEquals(ModelConfigError.INVALID, modelConfigInputError(first, first.copy(model = "界".repeat(86)), ""))
            assertTrue(editor.save(first.copy(model = "updated-model"), ""))
            assertEquals(listOf("synthetic-upstream-key", ""), keys)
            assertTrue(assertNotNull(editor.config).keyConfigured)
        }
    }

    @Test
    fun mixedCaseProviderSchemesRoundTripWithoutReplacingExistingKeys() = runTest {
        val defaultAddress = "HTTPS://provider.example.test/v1"
        val extraAddress = "hTtPs://other.example.test/v1"
        val response = configured.replace("https://provider.example.test/v1", defaultAddress).replace(
            "\"providers\":[]",
            """"providers":[{"id":"p1","name":"备用","baseUrl":"$extraAddress","keyConfigured":true,"catalog":[{"id":"alt","name":"备用模型","model":"alt-model","vision":false}]}]""",
        )
        var saved = false
        HttpClient(MockEngine { request ->
            if (request.method == HttpMethod.Put) {
                val body = Json.parseToJsonElement((request.body as TextContent).text).jsonObject
                val provider = body.getValue("providers").jsonArray.single().jsonObject
                assertEquals(defaultAddress, body.getValue("baseUrl").jsonPrimitive.content)
                assertEquals(extraAddress, provider.getValue("baseUrl").jsonPrimitive.content)
                assertEquals("", body.getValue("apiKey").jsonPrimitive.content)
                assertEquals("", provider.getValue("apiKey").jsonPrimitive.content)
                saved = true
            }
            respond(response)
        }) { followRedirects = false }.use { http ->
            val editor = ModelConfigEditor(ModelConfigClient(http, origin), token, { true }) {}
            assertTrue(editor.load())
            val original = assertNotNull(editor.config)
            val provider = original.providers.single()
            assertEquals(defaultAddress, original.baseUrl)
            assertEquals(extraAddress, provider.baseUrl)
            assertTrue(editor.save(original.copy(model = "new-model", providers = listOf(provider.copy(name = "新名称"))), ""))
            assertTrue(saved)
            assertEquals(ModelConfigError.KEY_REQUIRED, modelConfigInputError(
                original, original.copy(baseUrl = defaultAddress.lowercase()), "",
            ))
            assertEquals(ModelConfigError.KEY_REQUIRED, modelConfigInputError(
                original, original.copy(providers = listOf(provider.copy(baseUrl = extraAddress.lowercase()))), "",
            ))
        }
    }

    @Test
    fun providerUrlsStillRejectOtherSchemesAndInvalidAddresses() = runTest {
        HttpClient(MockEngine { respond(configured) }) { followRedirects = false }.use { http ->
            val original = ModelConfigClient(http, origin).load(token)
            val provider = ModelConfigProvider("p1", "备用", "https://other.example.test/v1", false,
                listOf(ModelConfigEntry("alt", "备用模型", "alt-model", false)))
            val invalid = listOf(
                "HTTP://other.example.test/v1",
                "httpſ://other.example.test/v1",
                "HTTPS://user@other.example.test/v1",
                "HTTPS://other.example.test:65536/v1",
                "HTTPS://other.example.test/v 1",
                "HTTPS://other.example.test/v1?query=1",
                "HTTPS://other.example.test/v1#fragment",
                "HTTPS://other.example.test/v1\\chat",
                "HTTPS://other.example.test/" + "x".repeat(2048),
            )
            for (address in invalid) {
                assertEquals(ModelConfigError.INVALID, modelConfigInputError(original, original.copy(baseUrl = address), "fake-key"))
                assertEquals(ModelConfigError.INVALID, modelConfigInputError(
                    original, original.copy(providers = listOf(provider.copy(baseUrl = address))), "", mapOf(provider.id to "fake-key"),
                ))
            }
        }
    }

    @Test
    fun providerKeysFollowProviderIdentityAndAddressAndStayOutsideGet() = runTest {
        val provider = ModelConfigProvider("p1", "图像", "https://other.example.test/v1", true,
            listOf(ModelConfigEntry("image", "读图", "image-v1", true)))
        val withProvider = configured.replace("\"providers\":[]", """"providers":[{"id":"p1","name":"图像","baseUrl":"https://other.example.test/v1","keyConfigured":true,"catalog":[{"id":"image","name":"读图","model":"image-v1","vision":true}]}]""")
        val providerRequests = mutableListOf<List<Pair<String, String>>>()
        HttpClient(MockEngine { request ->
            assertEquals("/api/admin/model-config", request.url.encodedPath)
            if (request.method == HttpMethod.Put) {
                val body = Json.parseToJsonElement((request.body as TextContent).text).jsonObject
                providerRequests += body.getValue("providers").jsonArray.map {
                    val item = it.jsonObject
                    assertEquals(setOf("id", "name", "baseUrl", "apiKey", "catalog"), item.keys)
                    item.getValue("id").jsonPrimitive.content to item.getValue("apiKey").jsonPrimitive.content
                }
                respond(if (providerRequests.last().isEmpty()) configured else withProvider)
            } else respond(withProvider)
        }) { followRedirects = false }.use { http ->
            val editor = ModelConfigEditor(ModelConfigClient(http, origin), token, { true }) {}
            assertTrue(editor.load())
            val original = assertNotNull(editor.config)
            assertEquals(listOf(provider), original.providers)
            val moved = provider.copy(baseUrl = "https://different.example.test/v1")
            assertEquals(ModelConfigError.KEY_REQUIRED, modelConfigInputError(original, original.copy(providers = listOf(moved)), ""))
            assertEquals(ModelConfigError.KEY_REQUIRED,
                modelConfigInputError(original, original.copy(providers = listOf(provider.copy(id = "new"))), ""))
            assertEquals(ModelConfigError.INVALID,
                modelConfigInputError(original, original.copy(catalog = original.catalog + provider.catalog), ""))
            assertEquals(ModelConfigError.INVALID,
                modelConfigInputError(original, original.copy(providers = listOf(provider.copy(catalog = emptyList()))), ""))
            assertEquals(ModelConfigError.INVALID, modelConfigInputError(
                original, original.copy(catalog = (1..16).map { ModelConfigEntry("m$it", "模型", "m$it", false) }), "",
            ))
            assertTrue(editor.save(original.copy(providers = listOf(provider.copy(name = "图片"))), ""))
            assertTrue(editor.save(original.copy(providers = listOf(moved)), "", mapOf("p1" to "synthetic-new-key")))
            assertTrue(editor.save(original.copy(providers = emptyList()), ""))
            assertEquals(listOf(listOf("p1" to ""), listOf("p1" to "synthetic-new-key"), emptyList()), providerRequests)
        }
    }

    @Test
    fun conflictBlocksAnotherPutUntilReloadAndIgnoresResultsFromRetiredSession() = runTest {
        var current = true
        var reads = 0
        var writes = 0
        val requested = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        HttpClient(MockEngine { request ->
            if (request.method == HttpMethod.Put) {
                writes++
                respond("""{"error":"model_config_changed"}""", HttpStatusCode.Conflict)
            } else if (reads++ == 0) {
                respond(configured)
            } else {
                requested.complete(Unit)
                release.await()
                respond(configured.replace("updated", "newer"))
            }
        }) { followRedirects = false }.use { http ->
            val editor = ModelConfigEditor(ModelConfigClient(http, origin), token, { current }) {}
            assertTrue(editor.load())
            val original = assertNotNull(editor.config)
            val edit = original.copy(model = "other-model")
            assertFalse(editor.save(edit, ""))
            assertEquals(ModelConfigError.CONFLICT, editor.error)
            assertFalse(editor.save(edit, ""))
            assertEquals(1, writes)
            val late = async { editor.load() }
            requested.await()
            assertTrue(editor.busy)
            current = false
            release.complete(Unit)
            assertFalse(late.await())
            assertEquals(original, editor.config)
        }
    }

    @Test
    fun rejectsCleartextAbuOriginBeforeAnyRequest() {
        HttpClient(MockEngine { error("no network request expected") }) { followRedirects = false }.use { http ->
            assertFailsWith<IllegalArgumentException> { ModelConfigClient(http, "http://abu.example.test") }
        }
    }

    @Test
    fun serverValidationKeepsLastConfirmedConfigAndAllowsCorrection() = runTest {
        val errors = listOf("invalid_request", "invalid_model_config", "model_key_required")
        var putCount = 0
        HttpClient(MockEngine { request ->
            if (request.method == HttpMethod.Get || putCount == errors.size) {
                respond(configured)
            } else {
                respond("""{"error":"${errors[putCount++]}"}""", HttpStatusCode.BadRequest)
            }
        }) { followRedirects = false }.use { http ->
            val editor = ModelConfigEditor(ModelConfigClient(http, origin), token, { true }) {}
            assertTrue(editor.load())
            val original = assertNotNull(editor.config)
            val edit = original.copy(model = "new-model")
            repeat(2) {
                assertFalse(editor.save(edit, ""))
                assertEquals(ModelConfigError.INVALID, editor.error)
            }
            assertFalse(editor.save(edit, ""))
            assertEquals(ModelConfigError.KEY_REQUIRED, editor.error)
            assertEquals(original, editor.config)
            assertTrue(editor.save(edit, "synthetic-replacement-key"))
            assertNull(editor.error)
        }
    }
}
