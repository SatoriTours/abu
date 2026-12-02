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
import kotlin.time.Instant

data class GmailStatus(val state: String, val email: String?, val attemptId: String?) {
    override fun toString() = "GmailStatus(state=$state)"
}
data class GmailStart(val attemptId: String, val authorizationUrl: String) {
    override fun toString() = "GmailStart(redacted)"
}
data class GmailSummary(val id: String, val from: String, val subject: String, val receivedAt: String, val snippet: String) {
    override fun toString() = "GmailSummary(redacted)"
}
data class GmailPage(val messages: List<GmailSummary>, val nextPageToken: String?) {
    override fun toString() = "GmailPage(count=${messages.size})"
}
data class GmailMessage(val summary: GmailSummary, val text: String, val truncated: Boolean) {
    override fun toString() = "GmailMessage(redacted)"
}
data class GmailDisconnect(val remoteRevocation: String)
class GmailException(val code: String, val statusCode: Int? = null) : Exception(code)

/** Fetches only from the user's Abu origin. The one browser URL is validated, never fetched by this client. */
class GmailClient(
    private val http: HttpClient, private val baseUrl: () -> String = { DEFAULT_SERVER_BASE_URL },
) {
    init { require(http.pluginOrNull(HttpRedirect) == null) { "Gmail HTTP client must disable redirects" } }

    suspend fun status(token:String):GmailStatus = request(token,"status",HttpMethod.Get) { statusOf(it) }

    suspend fun start(token:String,email:String):GmailStart {
        val origin=normalizeServerBaseUrl(baseUrl(),false) ?: throw GmailException("https_required")
        checkEmail(email)
        return request(token,"start",HttpMethod.Post,body=buildJsonObject { put("email",email) },origin=origin) {
            it.exact("attemptId","authorizationUrl")
            val attempt=it.string("attemptId").also { id -> require(ref.matches(id)) }
            val raw=it.string("authorizationUrl")
            require(raw.length <= 4096 && raw.startsWith(googleAuthorize+"?") && raw.none { c -> c <= ' ' || c >= '\u007f' || c == '\\' || c == '#' })
            val u=Url(raw)
            val p=u.parameters
            require(p.names()==authKeys && p.names().all { k -> p.getAll(k)?.size==1 })
            require(p["response_type"]=="code" && p["scope"]==scope && p["access_type"]=="offline" &&
                p["redirect_uri"]=="$origin/oauth/gmail/callback" && p["code_challenge_method"]=="S256" &&
                ref.matches(p["state"].orEmpty()) && ref.matches(p["code_challenge"].orEmpty()) &&
                p["prompt"]=="consent select_account" && p["client_id"].orEmpty().matches(clientId))
            GmailStart(attempt,raw)
        }
    }

    suspend fun confirm(token:String,attemptId:String,email:String,browserCode:String):GmailStatus {
        checkAttempt(attemptId);checkEmail(email)
        if (browserCode.length!=8 || browserCode.any { it !in '0'..'9' }) throw GmailException("invalid_browser_code")
        return request(token,"confirm",HttpMethod.Post,body=buildJsonObject { put("attemptId",attemptId);put("email",email);put("browserCode",browserCode) }) {
            statusOf(it).also { result -> require(result.state=="connected" && result.email.equals(email,true)) }
        }
    }
    suspend fun cancel(token:String,attemptId:String) {
        checkAttempt(attemptId)
        request(token,"cancel",HttpMethod.Post,body=buildJsonObject { put("attemptId",attemptId) }) { Unit }
    }
    suspend fun inbox(token:String,pageToken:String?=null):GmailPage {
        if (pageToken!=null && !cursor.matches(pageToken)) throw GmailException("invalid_page")
        return request(token,"inbox",HttpMethod.Get,page=pageToken) {
            val rows=it.getValue("messages").jsonArray
            require(rows.size<=10 && it.keys.all { k -> k=="messages" || k=="nextPageToken" })
            val messages=rows.map { row -> summary(row.jsonObject) }
            val next=it.optional("nextPageToken")
            require(messages.distinctBy { m -> m.id }.size==messages.size && (next==null || cursor.matches(next) && next!=pageToken))
            GmailPage(messages,next)
        }
    }
    suspend fun message(token:String,id:String):GmailMessage {
        if (!messageID.matches(id)) throw GmailException("invalid_request")
        return request(token,"messages/$id",HttpMethod.Get) {
            it.exact("summary","text","truncated")
            val s=summary(it.getValue("summary").jsonObject);require(s.id==id)
            val text=it.string("text");require(botCodePoints(text) in 0..32768)
            val flag=it.getValue("truncated").jsonPrimitive;require(!flag.isString)
            GmailMessage(s,text,flag.boolean)
        }
    }
    suspend fun disconnect(token:String):GmailDisconnect = request(token,"disconnect",HttpMethod.Post) {
        it.exact("remoteRevocation");GmailDisconnect(it.string("remoteRevocation").also { r -> require(r in setOf("confirmed","unknown","not_applicable")) })
    }

    private fun statusOf(obj:JsonObject):GmailStatus {
        require(obj.keys.all { it in setOf("state","email","attemptId") })
        val state=obj.string("state");val email=obj.optional("email");val attempt=obj.optional("attemptId")
        require(when(state) {
            "connected","reconnect_required" -> email!=null && attempt==null
            "authorizing","awaiting_confirmation" -> email!=null && attempt!=null && ref.matches(attempt)
            "disconnected","unconfigured" -> email==null && attempt==null
            else -> false
        })
        if (email!=null) checkEmail(email)
        return GmailStatus(state,email,attempt)
    }
    private fun summary(obj:JsonObject):GmailSummary {
        obj.exact("id","from","subject","receivedAt","snippet")
        val id=obj.string("id");require(messageID.matches(id))
        fun bounded(k:String)=obj.string(k).also { require(botCodePoints(it) in 0..512) }
        return GmailSummary(id,bounded("from"),bounded("subject"),obj.string("receivedAt").also { Instant.parse(it) },bounded("snippet"))
    }

    private suspend fun <T> request(token:String,path:String,verb:HttpMethod,page:String?=null,body:JsonObject?=null,origin:String=baseUrl().trimEnd('/'),parse:(JsonObject)->T):T {
        val secureOrigin=normalizeServerBaseUrl(origin,false) ?: throw GmailException("https_required")
        if (!isValidSessionToken(token)) throw GmailException("unauthorized",401)
        return try {
            http.prepareRequest("$secureOrigin/api/gmail/$path") {
                method=verb;expectSuccess=false;bearerAuth(token)
                if(page!=null) parameter("pageToken",page)
                if(body!=null){contentType(ContentType.Application.Json);setBody(body.toString())}
            }.execute { response ->
                val status=response.status.value
                val ok=if(path=="cancel") status==204 else status==200
                val bound=if(ok) 256L*1024 else 4096L
                val packet=response.bodyAsChannel().readBuffer(bound+1)
                if(packet.size>bound) throw GmailException("response_too_large",status)
                val raw=packet.readByteArray()
                if(!ok) {
                    val remote=runCatching { parseAppJson(raw).string("error") }.getOrNull()
                    throw GmailException(remote?.takeIf { it in errors } ?: "http_error",status)
                }
                try {
                    if(path=="cancel") {require(raw.isEmpty());parse(JsonObject(emptyMap()))} else parse(parseAppJson(raw))
                } catch (_:Exception) { throw GmailException("invalid_response",status) }
            }
        } catch (cancelled:CancellationException) { throw cancelled }
        catch(f:GmailException) { throw f }
        catch(_:Exception) { throw GmailException("connection_failed") }
    }
    private fun JsonObject.optional(k:String)=if(containsKey(k)) string(k) else null
    private fun checkAttempt(s:String){if(!ref.matches(s)) throw GmailException("attempt_invalid")}
    private fun checkEmail(s:String){if(s.length !in 3..254 || s.count{it=='@'}!=1 || s.startsWith('@') || s.endsWith('@') || s.any{it<=' '||it>='\u007f'})throw GmailException("invalid_email")}
    private companion object {
        const val googleAuthorize="https://accounts.google.com/o/oauth2/v2/auth"
        const val scope="https://www.googleapis.com/auth/gmail.readonly"
        val ref=Regex("[A-Za-z0-9_-]{43}")
        val cursor=Regex("[A-Za-z0-9_-]{1,4096}")
        val messageID=Regex("[A-Za-z0-9_-]{1,128}")
        val clientId=Regex("[A-Za-z0-9._-]{1,512}")
        val authKeys=setOf("client_id","response_type","scope","access_type","prompt","redirect_uri","state","code_challenge","code_challenge_method")
        val errors=setOf("invalid_request","invalid_email","invalid_browser_code","invalid_page","body_too_large","gmail_unconfigured","unauthorized","gmail_not_connected","reconnect_required","attempt_invalid","mailbox_mismatch","gmail_busy","gmail_request_ended","gmail_unavailable","gmail_rate_limited","message_not_found","message_too_large","storage_unavailable")
    }
}
