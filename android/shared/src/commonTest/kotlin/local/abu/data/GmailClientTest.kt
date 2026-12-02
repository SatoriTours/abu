package local.abu.data

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kotlin.test.*

class GmailClientTest {
    private val ref = "a".repeat(43)
    private val scope = "https://www.googleapis.com/auth/gmail.readonly"
    private val base = "https://family.example.test"
    private val authUrl = "https://accounts.google.com/o/oauth2/v2/auth?" + listOf(
        "client_id" to "fake.apps.googleusercontent.com", "response_type" to "code",
        "redirect_uri" to "$base/oauth/gmail/callback", "scope" to scope, "access_type" to "offline",
        "prompt" to "consent select_account", "state" to ref, "code_challenge" to ref, "code_challenge_method" to "S256",
    ).formUrlEncode().replace("consent%20select_account","consent+select_account") // net/url.Values.Encode uses + for space

    @Test fun startAllowsOnlyPinnedGoogleAndOwnExactHttpsCallback() = runBlocking {
        val urls = listOf(authUrl, authUrl.replace("accounts.google.com/", "accounts.google.com.bad/"),
            authUrl.replace("family.example.test","other.example.test"), "$authUrl&client_secret=unknown",
            "$authUrl&state=$ref", authUrl.replace("gmail.readonly","gmail.modify"), authUrl.replace("S256","plain"))
        for ((index, url) in urls.withIndex()) {
            HttpClient(MockEngine { r ->
                assertEquals(HttpMethod.Post,r.method); assertEquals("/api/gmail/start",r.url.encodedPath)
                assertEquals("Bearer member",r.headers[HttpHeaders.Authorization])
                assertEquals("member@example.test",Json.parseToJsonElement(r.body.toByteArray().decodeToString()).jsonObject["email"]!!.jsonPrimitive.content)
                respond(buildJsonObject { put("attemptId",ref);put("authorizationUrl",url) }.toString())
            }) { followRedirects=false }.use {
                val g=GmailClient(it){base}
                if (index==0) {
                    val result=g.start("member","member@example.test");assertEquals(url,result.authorizationUrl)
                    assertFalse(result.toString().contains(ref))
                } else assertEquals("invalid_response",assertFailsWith<GmailException>{g.start("member","member@example.test")}.code)
            }
        }
    }
    @Test fun listAndTextDetailAreReadOnlyAndDoNotFollowLinks() = runBlocking {
        val summary="""{"id":"m1","from":"sender","subject":"hello","receivedAt":"2027-01-02T12:00:00Z","snippet":"preview"}"""
        var count=0
        HttpClient(MockEngine { r ->
            count++;assertEquals(HttpMethod.Get,r.method);assertEquals("family.example.test",r.url.host)
            when(r.url.encodedPath){
                "/api/gmail/inbox" -> respond("""{"messages":[$summary],"nextPageToken":"cursor_1"}""")
                "/api/gmail/messages/m1" -> respond("""{"summary":$summary,"text":"https://untrusted.invalid/ is text only","truncated":false}""")
                else -> error("unexpected request")
            }
        }) { followRedirects=false }.use {
            val g=GmailClient(it){base};val page=g.inbox("member")
            assertEquals("m1",page.messages.single().id);assertEquals("cursor_1",page.nextPageToken)
            assertTrue(g.message("member","m1").text.contains("untrusted.invalid"))
            assertFails{g.message("member","../inbox")};assertEquals(2,count)
        }
    }
    @Test fun proofIsEightAsciiDigitsInConfirmedRequestBodyOnly() = runBlocking {
        var calls=0
        HttpClient(MockEngine { r ->
            calls++
            assertEquals("/api/gmail/confirm",r.url.encodedPath)
            assertTrue(r.url.parameters.isEmpty())
            val body=Json.parseToJsonElement(r.body.toByteArray().decodeToString()).jsonObject
            assertEquals("00123456",body.getValue("browserCode").jsonPrimitive.content)
            assertEquals(ref,body.getValue("attemptId").jsonPrimitive.content)
            respond("""{"state":"connected","email":"member@example.test"}""")
        }) { followRedirects=false }.use {
            val g=GmailClient(it){base}
            assertEquals("invalid_browser_code",assertFailsWith<GmailException> { g.confirm("member",ref,"member@example.test","１２３４５６７８") }.code)
            assertEquals("connected",g.confirm("member",ref,"member@example.test","00123456").state)
            assertEquals(1,calls)
        }
    }
    @Test fun noMailboxRequestOrBearerOverCleartext() = runBlocking {
        var sent=false
        HttpClient(MockEngine { sent=true; respond("") }) { followRedirects=false }.use {
            val g=GmailClient(it){"http://family.example.test"}
            assertEquals("https_required",assertFailsWith<GmailException>{g.status("member")}.code)
            assertEquals("https_required",assertFailsWith<GmailException>{g.inbox("member")}.code)
            assertFalse(sent)
        }
    }
}
