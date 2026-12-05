package local.abu.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import java.io.File
import java.security.MessageDigest
import local.abu.BuildConfig

/** SharedPreferences 实现：只存渠道、开关和最近一次检查结果。 */
class AndroidUpdatePreferences(context: Context) : UpdatePreferenceStore {
    private val preferences = context.getSharedPreferences("app_updates", Context.MODE_PRIVATE)

    override fun getString(key: String): String? = preferences.getString(key, null)

    override fun putString(key: String, value: String?) {
        preferences.edit().apply {
            if (value == null) remove(key) else putString(key, value)
        }.apply()
    }
}

/** 读取已安装的本地.abu 包的包名、版本与签名证书摘要。 */
class AndroidInstalledApp(private val context: Context) {
    fun identity(): ApkIdentity {
        val info = context.packageManager.getPackageInfo(context.packageName, signatureFlags())
        return ApkIdentity(
            packageName = info.packageName,
            versionCode = versionCode(info),
            versionName = info.versionName.orEmpty(),
            signerCertSha256 = signerDigests(info),
        )
    }

    private fun signatureFlags(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }
}

/** 读取下载好的 APK 文件的包名、版本与签名证书摘要；文件不可读时返回 null。 */
object AndroidApkInspector {
    fun identity(context: Context, apk: File): ApkIdentity? {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }
        val info = try {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageArchiveInfo(apk.absolutePath, flags)
        } catch (error: Exception) {
            null
        } ?: return null
        return ApkIdentity(
            packageName = info.packageName,
            versionCode = versionCode(info),
            versionName = info.versionName.orEmpty(),
            signerCertSha256 = signerDigests(info),
        )
    }
}

private fun versionCode(info: PackageInfo): Long =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        info.longVersionCode
    } else {
        @Suppress("DEPRECATION")
        info.versionCode.toLong()
    }

private fun signerDigests(info: PackageInfo): List<String> {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        val signing = info.signingInfo ?: return emptyList()
        val signers = signing.apkContentsSigners ?: return emptyList()
        return signers.map { sha256(it.toByteArray()) }
    }
    @Suppress("DEPRECATION")
    val signatures = info.signatures ?: return emptyList()
    return signatures.map { sha256(it.toByteArray()) }
}

private fun sha256(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { byte -> "%02x".format(byte) }

/**
 * 系统安装入口：APK 只通过受控 content URI 暴露，不导出文件、不用 file://。
 *
 * 需要“允许来自此来源”时只打开本应用的系统设置页，用户回来后再主动触发安装。
 */
class AndroidInstallGateway(private val context: Context) : UpdateInstallGateway {

    override fun canRequestPackageInstalls(): Boolean =
        context.packageManager.canRequestPackageInstalls()

    override fun requestInstallPermission() {
        val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + context.packageName))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }

    override fun launchInstaller(apk: File): Boolean {
        if (!BuildConfig.ABU_UPDATER_ENABLED) return false
        val uri = try {
            FileProvider.getUriForFile(context, context.packageName + ".update.fileprovider", apk)
        } catch (error: Exception) {
            return false
        }
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return runCatching { context.startActivity(intent) }.isSuccess
    }
}

/**
 * UI 侧唯一入口：创建设置页需要的控制器。
 *
 * 普通 Debug 包（`local.abu.debug`）没有 REQUEST_INSTALL_PACKAGES、没有 FileProvider，
 * [BuildConfig.ABU_UPDATER_ENABLED] 为 false，控制器会保持 supported=false 并拒绝安装，
 * 因此测试包不会被当成可自更新的正式包。
 */
object AbuUpdater {
    /** 更新缓存目录：应用私有 cache/update，文件只用于系统安装确认。 */
    fun cacheDirectory(context: Context): File = File(context.applicationContext.cacheDir, "update")

    fun create(
        context: Context,
        scope: CoroutineScope,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): UpdateController {
        val app = context.applicationContext
        val transport = HttpsUpdateTransport()
        val installedApp = AndroidInstalledApp(app)
        return UpdateController(
            scope = scope,
            installed = { installedApp.identity() },
            installedChannel = { channelFromBuild() },
            inspectApk = { apk -> AndroidApkInspector.identity(app, apk) },
            settings = UpdateSettings(AndroidUpdatePreferences(app), defaultChannel = channelFromBuild() ?: UpdateChannel.STABLE),
            transport = transport,
            downloader = UpdateDownloader(transport, cacheDirectory(app)),
            gateway = AndroidInstallGateway(app),
            supported = BuildConfig.ABU_UPDATER_ENABLED,
            ioDispatcher = ioDispatcher,
        )
    }

    private fun channelFromBuild(): UpdateChannel? = UpdateChannel.fromKey(BuildConfig.ABU_BUILD_CHANNEL)
}
