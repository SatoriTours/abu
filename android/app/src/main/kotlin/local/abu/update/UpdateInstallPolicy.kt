package local.abu.update

/** 一个 APK（已安装应用或下载完的更新包）在安装策略里需要的身份信息。 */
data class ApkIdentity(
    val packageName: String,
    val versionCode: Long,
    val versionName: String,
    val signerCertSha256: List<String>,
)

sealed interface InstallDecision {
    data object Installable : InstallDecision
    data class Refused(val failure: UpdateFailure, val detail: String) : InstallDecision
}

/**
 * 允许交给系统安装之前的全部判断：包名、版本、单签名者、证书固定、拒绝降级。
 *
 * 这些条件只看数据，不碰系统 API，因此可以对下载包与已安装包同时做同一套判断。
 */
object UpdateInstallPolicy {
    const val EXPECTED_CERTIFICATE: String = UpdateProtocol.CERT_SHA256

    fun evaluate(
        installed: ApkIdentity,
        release: UpdateRelease,
        apk: ApkIdentity,
        expectedCertificate: String = EXPECTED_CERTIFICATE,
    ): InstallDecision {
        if (apk.packageName != UpdateProtocol.PACKAGE_NAME) {
            return InstallDecision.Refused(UpdateFailure.PACKAGE_MISMATCH, "更新包名是 " + apk.packageName)
        }
        if (apk.versionCode != release.versionCode) {
            return InstallDecision.Refused(UpdateFailure.VERSION_MISMATCH, "更新包 versionCode 与更新信息不一致")
        }
        if (apk.versionName != release.versionName) {
            return InstallDecision.Refused(UpdateFailure.VERSION_MISMATCH, "更新包 versionName 与更新信息不一致")
        }
        if (apk.signerCertSha256.size != 1) {
            return InstallDecision.Refused(UpdateFailure.SIGNATURE_MISMATCH, "更新包签名者必须恰好 1 个")
        }
        if (!apk.signerCertSha256.single().equals(expectedCertificate, ignoreCase = true)) {
            return InstallDecision.Refused(UpdateFailure.SIGNATURE_MISMATCH, "更新包证书与固定发布证书不一致")
        }
        if (installed.packageName != UpdateProtocol.PACKAGE_NAME) {
            return InstallDecision.Refused(UpdateFailure.INSTALL_UNSUPPORTED, "当前安装是 " + installed.packageName)
        }
        if (installed.signerCertSha256.size != 1 ||
            !installed.signerCertSha256.single().equals(expectedCertificate, ignoreCase = true)
        ) {
            return InstallDecision.Refused(UpdateFailure.SIGNATURE_MISMATCH, "已安装包证书与固定发布证书不一致")
        }
        if (release.versionCode <= installed.versionCode) {
            return InstallDecision.Refused(UpdateFailure.DOWNGRADE, "更新包 versionCode 不高于已安装版本")
        }
        return InstallDecision.Installable
    }
}
