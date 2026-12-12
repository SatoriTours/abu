package local.abu

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import local.abu.data.Bot
import local.abu.data.BotAvatar
import local.abu.data.BrowserClient
import local.abu.data.DEFAULT_BOT_ID
import local.abu.data.normalizeServerBaseUrl
import local.abu.platform.createHealthHttpClient
import local.abu.ui.components.BrowserScreen
import local.abu.ui.model.BrowserState

/**
 * Debug-only probe for the real browser screen. The server and disposable token arrive only
 * through the launch Intent; nothing is stored in connections or shared preferences.
 */
class BrowserProbeActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val server = intent.getStringExtra("server").orEmpty()
        val token = intent.getStringExtra("token").orEmpty()
        val botId = intent.getStringExtra("botId")?.takeIf { it.isNotBlank() } ?: DEFAULT_BOT_ID
        val base = normalizeServerBaseUrl(server, allowCleartext = true)
        if (base == null || token.length < 32) {
            finish()
            return
        }
        val http = createHealthHttpClient()
        val client = BrowserClient(http) { base }
        val bots = listOf(Bot(DEFAULT_BOT_ID, "阿布", "", BotAvatar.ABU, 1))
        setContent {
            MaterialTheme {
                val state = remember { BrowserState(client) }
                val scope = rememberCoroutineScope()
                BrowserScreen(
                    state = state,
                    token = token,
                    bots = bots,
                    initialBotId = botId,
                    onBack = { finish() },
                    onUnauthorized = { finish() },
                    scope = scope,
                )
            }
        }
    }
}
