package local.abu

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import local.abu.notifications.NotificationRoute
import local.abu.notifications.parseNotificationRoute
import local.abu.ui.AbuApp
import local.abu.ui.model.AndroidConnectionStorage
import local.abu.ui.model.AndroidSavedConnectionsStorage
import local.abu.ui.model.SharedPrefsMiniappUsageStorage
import local.abu.ui.model.ConnectionModelPreferences
import local.abu.ui.model.SharedPrefsConnectionModelStorage
import local.abu.ui.model.SavedConnections
import local.abu.ui.model.activeSavedConnection
import local.abu.ui.model.ConnectionPreference
import local.abu.ui.model.IncomingShareRequest
import local.abu.ui.model.SharedPrefsDraftStorage
import local.abu.ui.model.parseIncomingShareIntent
import local.abu.ui.theme.AbuTheme
import local.abu.ui.theme.ThemePreference

class MainActivity : ComponentActivity() {
    private var pendingNotificationRoute by mutableStateOf<NotificationRoute?>(null)
    private var pendingIncomingShare by mutableStateOf<IncomingShareRequest?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            pendingNotificationRoute = parseNotificationRoute(intent)
            pendingIncomingShare = parseIncomingShareIntent(intent)
        }
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        val prefs = getSharedPreferences("appearance", MODE_PRIVATE)
        val theme = ThemePreference(
            load = { prefs.getString("mode", null) },
            save = { prefs.edit().putString("mode", it).apply() }
        )
        val connectionStorage = AndroidConnectionStorage(applicationContext)
        val connection = ConnectionPreference(
            storage = connectionStorage,
            allowCleartext = BuildConfig.DEBUG,
        )
        val savedConnections = SavedConnections(
            storage = AndroidSavedConnectionsStorage(applicationContext, connectionStorage),
            initialActive = activeSavedConnection(connection),
        )
        val connectionModels = ConnectionModelPreferences(SharedPrefsConnectionModelStorage(applicationContext))
        val drafts = SharedPrefsDraftStorage(applicationContext)
        setContent {
            val dark = theme.mode.isDark(isSystemInDarkTheme())
            SideEffect {
                val bars = if (dark) SystemBarStyle.dark(0x00121216)
                    else SystemBarStyle.light(0x00FBFBFD, 0xFF1D1B26.toInt())
                enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
            }
            AbuTheme(dark) {
                AbuApp(
                    theme = theme,
                    connection = connection,
                    drafts = drafts,
                    savedConnections = savedConnections,
                    connectionModels = connectionModels,
                    miniappUsageStorage = SharedPrefsMiniappUsageStorage(applicationContext),
                    notificationRoute = pendingNotificationRoute,
                    onConsumeNotificationRoute = { pendingNotificationRoute = null },
                    incomingShare = pendingIncomingShare,
                    onConsumeIncomingShare = { pendingIncomingShare = null },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        parseNotificationRoute(intent)?.let { route ->
            pendingNotificationRoute = route
        }
        parseIncomingShareIntent(intent)?.let { share ->
            pendingIncomingShare = share
        }
    }
}
