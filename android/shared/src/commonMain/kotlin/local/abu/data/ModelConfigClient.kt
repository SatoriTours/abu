package local.abu.data

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpRedirect
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.plugins.pluginOrNull
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.*
import io.ktor.utils.io.readBuffer
import kotlinx.io.readByteArray
import kotlinx.serialization.json.*
import kotlin.coroutines.cancellation.CancellationException

data class ModelConfigEntry(val id: String, val name: String, val model: String, val vision: Boolean)

data class ModelConfigProvider(
    val id: String,
    val name: String,
    val baseUrl: String,
    val keyConfigured: Boolean,
    val catalog: List<ModelConfigEntry>,
)

data class ModelConfig(
    val baseUrl: String,
    val model: String,
    val keyConfigured: Boolean,
    val revision: String,
    val catalog: List<ModelConfigEntry>,
    val providers: List<ModelConfigProvider> = emptyList(),
)

enum class ModelConfigError {
    UNAUTHORIZED, FORBIDDEN, UNSUPPORTED, KEY_REQUIRED, INVALID, CONFLICT, UNAVAILABLE,
}

class ModelConfigException(val error: ModelConfigError) : Exception(error.name)

private val modelConfigId = Regex("[a-zA-Z0-9_-]{1,64}")
const val MODEL_CATALOG_LIMIT = 16
const val MODEL_PROVIDER_LIMIT = 7

private fun validModelName(name: String) = name.isNotBlank() && name.encodeToByteArray().size <= 256
private fun validDisplayName(name: String) = name.isNotBlank() && botCodePoints(name) in 1..60

private fun validCatalog(catalog: List<ModelConfigEntry>): Boolean =
    catalog.size <= MODEL_CATALOG_LIMIT && catalog.distinctBy { it.id }.size == catalog.size &&
        catalog.all {
            modelConfigId.matches(it.id) && validDisplayName(it.name) &&
                validModelName(it.model)
        }

private fun validProviders(config: ModelConfig): Boolean =
    config.providers.size <= MODEL_PROVIDER_LIMIT && config.providers.distinctBy { it.id }.size == config.providers.size &&
        config.providers.all { modelConfigId.matches(it.id) && validDisplayName(it.name) && it.catalog.isNotEmpty() } &&
        validCatalog(config.catalog + config.providers.flatMap { it.catalog })

private fun validProviderUrl(value: String): Boolean {
    val https = "https://"
    return value.take(https.length).lowercase() == https &&
        value.encodeToByteArray().size <= 2048 && value.none { it.isWhitespace() || it.isISOControl() || it in "?#\\" } &&
        normalizeServerBaseUrl(https + value.substring(https.length).substringBefore('/'), false) != null
}

private fun validReplacementKey(key: String) =
    (key.isEmpty() || key.isNotBlank()) && key.encodeToByteArray().size <= 4096 && key.none { it.isISOControl() }

fun modelConfigInputError(
    original: ModelConfig, edit: ModelConfig, apiKey: String, providerKeys: Map<String, String> = emptyMap(),
): ModelConfigError? {
    if (!validProviderUrl(edit.baseUrl) || !validModelName(edit.model) || !validProviders(edit) ||
        edit.revision.isBlank() || edit.revision != original.revision || !validReplacementKey(apiKey) ||
        edit.providers.any { !validProviderUrl(it.baseUrl) } ||
        providerKeys.any { (id, key) -> !validReplacementKey(key) || edit.providers.none { it.id == id } }
    ) return ModelConfigError.INVALID
    if (apiKey.isEmpty() && (!original.keyConfigured || edit.baseUrl != original.baseUrl) ||
        edit.providers.any { provider ->
            providerKeys[provider.id].isNullOrEmpty() && original.providers.none {
                it.id == provider.id && it.baseUrl == provider.baseUrl && it.keyConfigured
            }
        }
    ) return ModelConfigError.KEY_REQUIRED
    return null
}

/** The upstream address and replacement key travel only in a PUT to the fixed HTTPS Abu origin. */
class ModelConfigClient(private val http: HttpClient, serverUrl: String) {
    private val endpoint = requireNotNull(normalizeServerBaseUrl(serverUrl, allowCleartext = false)) +
        "/api/admin/model-config"

    init {
        require(http.pluginOrNull(HttpRedirect) == null)
    }

    suspend fun load(token: String): ModelConfig = request(token, HttpMethod.Get, decode = ::parseConfig)

    suspend fun save(
        token: String, original: ModelConfig, edit: ModelConfig, apiKey: String, providerKeys: Map<String, String> = emptyMap(),
    ): ModelConfig {
        modelConfigInputError(original, edit, apiKey, providerKeys)?.let { throw ModelConfigException(it) }
        return request(token, HttpMethod.Put, buildJsonObject {
            put("baseUrl", edit.baseUrl)
            put("model", edit.model)
            put("apiKey", apiKey)
            put("revision", edit.revision)
            putCatalog(edit.catalog)
            putJsonArray("providers") {
                for (provider in edit.providers) addJsonObject {
                    put("id", provider.id)
                    put("name", provider.name)
                    put("baseUrl", provider.baseUrl)
                    put("apiKey", providerKeys[provider.id].orEmpty())
                    putCatalog(provider.catalog)
                }
            }
        }, decode = ::parseConfig)
    }

    suspend fun probe(token: String, revision: String, provider: String, baseUrl: String,
        model: String, apiKey: String, operation: String): List<String> =
        request(token, HttpMethod.Post, buildJsonObject {
            put("revision", revision)
            put("providerId", provider)
            put("baseUrl", baseUrl)
            put("model", model)
            put("apiKey", apiKey)
            put("operation", operation)
            put("confirm", true)
        }, "/probe") { root ->
            require(root.strictBoolean("ok"))
            root["models"]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList()
        }

    suspend fun finance(token: String, edits: JsonObject? = null): JsonObject =
        request(token, if (edits == null) HttpMethod.Get else HttpMethod.Put, edits, finance = true) { it }

    suspend fun financeUsage(token: String): JsonObject =
        request(token, HttpMethod.Get, suffix = "/usage", finance = true) { it }

    private suspend fun <T> request(token: String, method: HttpMethod, body: JsonObject? = null,
        suffix: String = "", finance: Boolean = false, decode: (JsonObject) -> T): T = try {
        require(isValidSessionToken(token))
        http.prepareRequest((if (finance) endpoint.removeSuffix("model-config") + "model-finance" else endpoint) + suffix) {
            this.method = method
            expectSuccess = false
            bearerAuth(token)
            if (body != null) {
                contentType(ContentType.Application.Json)
                setBody(body.toString())
            }
        }.execute { response ->
            val status = response.status.value
            val bound = if (status != 200) 4096L else if (finance && suffix == "/usage") 512L * 1024 else 96L * 1024
            val buffer = response.bodyAsChannel().readBuffer(bound + 1)
            val bytes = buffer.readByteArray()
            if (status != 200) {
                val code = if (bytes.size <= bound) runCatching { parseAppJson(bytes).string("error") }.getOrNull() else null
                val error = when (status) {
                    401 -> ModelConfigError.UNAUTHORIZED
                    403 -> ModelConfigError.FORBIDDEN
                    404, 405 -> ModelConfigError.UNSUPPORTED
                    409 -> if (code == "model_config_changed") ModelConfigError.CONFLICT else ModelConfigError.UNAVAILABLE
                    400 -> when (code) {
                        "model_key_required" -> ModelConfigError.KEY_REQUIRED
                        "invalid_request", "invalid_model_config" -> ModelConfigError.INVALID
                        else -> ModelConfigError.UNAVAILABLE
                    }
                    else -> ModelConfigError.UNAVAILABLE
                }
                throw ModelConfigException(error)
            }
            require(bytes.size <= bound)
            decode(parseAppJson(bytes))
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: ModelConfigException) {
        throw e
    } catch (_: Exception) {
        throw ModelConfigException(ModelConfigError.UNAVAILABLE)
    }

    private fun parseConfig(root: JsonObject): ModelConfig {
        root.exact("baseUrl", "model", "keyConfigured", "revision", "catalog", "providers")
        return ModelConfig(
            root.string("baseUrl"),
            root.string("model"),
            root.strictBoolean("keyConfigured"),
            root.string("revision").also { require(it.isNotBlank()) },
            root.catalog(),
            root.getValue("providers").jsonArray.map {
                val provider = it.jsonObject
                provider.exact("id", "name", "baseUrl", "keyConfigured", "catalog")
                ModelConfigProvider(
                    provider.string("id"), provider.string("name"), provider.string("baseUrl"),
                    provider.strictBoolean("keyConfigured"), provider.catalog(),
                )
            },
        ).also { require(validProviders(it)) }
    }

    private fun JsonObject.catalog(): List<ModelConfigEntry> = getValue("catalog").jsonArray.map {
        val item = it.jsonObject
        item.exact("id", "name", "model", "vision")
        ModelConfigEntry(item.string("id"), item.string("name"), item.string("model"), item.strictBoolean("vision"))
    }

    private fun JsonObjectBuilder.putCatalog(catalog: List<ModelConfigEntry>) = putJsonArray("catalog") {
        for (entry in catalog) addJsonObject {
            put("id", entry.id)
            put("name", entry.name)
            put("model", entry.model)
            put("vision", entry.vision)
        }
    }

    private fun JsonObject.strictBoolean(key: String): Boolean =
        getValue(key).jsonPrimitive.let { require(!it.isString); it.boolean }
}
