package local.abu.update

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 设置页“应用更新”区域需要渲染的全部字段。
 *
 * - [installedVersionName]/[installedVersionCode]：当前安装的版本；
 * - [installedChannel]：已装包来自哪个渠道（null 表示非渠道安装，如本地构建）；
 * - [selectedChannel]：用户选择的渠道，切换后立即持久化；
 * - [autoCheckEnabled]：前台自动检查开关；
 * - [phase]：当前检查/下载/安装状态，见 [UpdatePhase]。
 */
data class UpdateState(
    val supported: Boolean,
    val installedVersionName: String,
    val installedVersionCode: Long,
    val installedChannel: UpdateChannel?,
    val selectedChannel: UpdateChannel,
    val autoCheckEnabled: Boolean,
    val lastCheckedAtMillis: Long?,
    val phase: UpdatePhase,
) {
    val installedChannelLabel: String
        get() = installedChannel?.label ?: "非渠道安装"
}

/**
 * 一次更新的可见状态。
 *
 * - [Idle]：还没检查过；
 * - [Checking]：正在检查；
 * - [UpToDate]：该渠道没有更高版本；
 * - [NotPublished]：该渠道还没有发布版本；
 * - [WaitingForStable]：已装测试版高于正式版，切回正式后等到更高的正式版；
 * - [Available]：有可用版本，可开始下载；
 * - [Downloading]：下载中，[Downloading.progress] 为 0..100；
 * - [ReadyToInstall]：包已验证，等待交给系统安装；
 * - [AwaitingInstallPermission]：需要用户先允许“安装未知来源应用”；
 * - [Failed]：失败原因，可重新检查或重试。
 */
sealed interface UpdatePhase {
    data object Idle : UpdatePhase
    data object Checking : UpdatePhase
    data object UpToDate : UpdatePhase
    data object NotPublished : UpdatePhase
    data class WaitingForStable(val latest: UpdateRelease, val installedVersionCode: Long) : UpdatePhase
    data class Available(val release: UpdateRelease) : UpdatePhase
    data class Downloading(val release: UpdateRelease, val progress: Int) : UpdatePhase
    data class ReadyToInstall(val release: UpdateRelease, val filePath: String) : UpdatePhase
    data class AwaitingInstallPermission(val release: UpdateRelease, val filePath: String) : UpdatePhase
    data class Failed(val failure: UpdateFailure, val detail: String) : UpdatePhase
}

/** 交给系统安装的能力；应用内实现使用 FileProvider + ACTION_VIEW，测试用假实现。 */
interface UpdateInstallGateway {
    fun canRequestPackageInstalls(): Boolean
    fun requestInstallPermission()
    fun launchInstaller(apk: File): Boolean
}

/**
 * 应用内更新的唯一状态机。
 *
 * 不持有家庭令牌，不连 Abu Go：[transport] 只访问固定 GitHub 仓库。渠道切换、取消下载和
 * 迟到的回调都通过代数（generation）作废，旧结果不会覆盖新状态。
 */
class UpdateController(
    private val scope: CoroutineScope,
    private val installed: () -> ApkIdentity,
    private val installedChannel: () -> UpdateChannel?,
    private val inspectApk: (File) -> ApkIdentity?,
    private val settings: UpdateSettings,
    private val transport: UpdateTransport,
    private val downloader: UpdateDownloader,
    private val gateway: UpdateInstallGateway,
    private val supported: Boolean,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    // 代数失效、状态写入与偏好/节流提交必须是一体的：旧回调即使已经跑起来，
    // 也只会在锁内看到新代数并放弃写入，不会把旧渠道的结果写回新状态。
    private val lock = Any()
    private val generation = java.util.concurrent.atomic.AtomicInteger(0)
    private var job: Job? = null
    private var automaticCheck = false

    private val _state: MutableStateFlow<UpdateState> = MutableStateFlow(initialState())
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    private fun initialState(): UpdateState {
        val preferences = settings.load()
        val identity = installed()
        return UpdateState(
            supported = supported,
            installedVersionName = identity.versionName,
            installedVersionCode = identity.versionCode,
            installedChannel = installedChannel(),
            selectedChannel = preferences.channel,
            autoCheckEnabled = preferences.autoCheck,
            lastCheckedAtMillis = preferences.lastCheckAtMillis,
            phase = UpdatePhase.Idle,
        )
    }

    /** 回到前台时调用；只有开关打开、节流到期且当前没有进行中的下载/待安装任务才会自动检查。 */
    fun onAppForeground() {
        val pending = synchronized(lock) {
            if (!_state.value.supported) return
            val preferences = settings.load()
            if (!preferences.autoCheck) return
            when (_state.value.phase) {
                is UpdatePhase.Checking,
                is UpdatePhase.Downloading,
                is UpdatePhase.ReadyToInstall,
                is UpdatePhase.AwaitingInstallPermission,
                -> return
                else -> Unit
            }
            if (!AutoCheckGate.due(clock(), preferences)) return
            startCheckLocked(automatic = true)
        }
        // 任务在锁内登记、锁外启动：旧 job 不可能在锁外覆盖新 job 的登记。
        pending?.start()
    }

    fun onAppBackground() {
        synchronized(lock) {
            if (automaticCheck) cancelCheck()
        }
    }

    /** 切换渠道：取消在途检查/下载，丢弃迟到结果，并立即生效。 */
    fun selectChannel(channel: UpdateChannel) {
        synchronized(lock) {
            if (_state.value.selectedChannel == channel) return
            beginWorkLocked()
            settings.saveChannel(channel)
            _state.update { it.copy(selectedChannel = channel, phase = UpdatePhase.Idle) }
        }
    }

    fun setAutoCheck(enabled: Boolean) {
        synchronized(lock) {
            if (!enabled && automaticCheck) cancelCheck()
            settings.saveAutoCheck(enabled)
            _state.update { it.copy(autoCheckEnabled = enabled) }
        }
    }

    /** 手动检查不受节流限制。 */
    fun checkNow() {
        val pending = synchronized(lock) { startCheckLocked() }
        pending?.start()
    }

    private fun startCheckLocked(automatic: Boolean = false): Job? {
        if (!_state.value.supported) {
            _state.update { it.copy(phase = UpdatePhase.Failed(UpdateFailure.INSTALL_UNSUPPORTED, "当前安装不支持应用内更新")) }
            return null
        }
        val channel = _state.value.selectedChannel
        val token = beginWorkLocked()
        automaticCheck = automatic
        _state.update { it.copy(phase = UpdatePhase.Checking) }
        return scope.launch(start = CoroutineStart.LAZY) { runCheck(channel, token) }.also { job = it }
    }

    fun cancelCheck() {
        synchronized(lock) {
            if (_state.value.phase !is UpdatePhase.Checking) return
            beginWorkLocked()
            _state.update { it.copy(phase = UpdatePhase.Idle) }
        }
    }

    fun download() {
        val pending = synchronized(lock) {
            val release = (_state.value.phase as? UpdatePhase.Available)?.release ?: return
            val token = beginWorkLocked()
            _state.update { it.copy(phase = UpdatePhase.Downloading(release, 0)) }
            scope.launch(start = CoroutineStart.LAZY) { runDownload(release, token) }.also { job = it }
        }
        pending.start()
    }

    /**
     * 暂存文件的独占所有权必须留在同一个 IO 协程的词法作用域里：
     * stage、同锁 token 校验与短 promote 都在 withContext(ioDispatcher) 的 try/finally 内完成，
     * 不把资源所有权跨调度器交回父协程。这样即使父调度器在窗口内被取消（prompt cancellation），
     * 也不会留下本次的私有临时文件。
     */
    private suspend fun runDownload(release: UpdateRelease, token: Int) {
        withContext(ioDispatcher) {
            var staged: UpdateDownloader.Staged? = null
            try {
                staged = downloader.stage(
                    release = release,
                    isCancelled = { !isCurrent(token) },
                    onProgress = { percent -> setPhase(UpdatePhase.Downloading(release, percent), token) },
                )
                // 同一把锁内确认 token 仍有效再原子提升；失效只销毁自己的临时文件。
                if (!promoteIfCurrent(token, staged, release)) downloader.discard(staged)
                staged = null
            } catch (cancelled: CancellationException) {
                staged?.let { downloader.discard(it) }
                throw cancelled
            } catch (error: UpdateException) {
                staged?.let { downloader.discard(it) }
                commitDownloadFailure(token, release, error)
            }
        }
    }

    private fun promoteIfCurrent(token: Int, staged: UpdateDownloader.Staged, release: UpdateRelease): Boolean =
        synchronized(lock) {
            if (generation.get() != token) return false
            val file = try {
                downloader.promote(staged)
            } catch (error: UpdateException) {
                downloader.discard(staged)
                _state.update { it.copy(phase = UpdatePhase.Failed(error.failure, error.detail)) }
                return true
            }
            _state.update { it.copy(phase = UpdatePhase.ReadyToInstall(release, file.absolutePath)) }
            true
        }

    private fun commitDownloadFailure(token: Int, release: UpdateRelease, error: UpdateException) {
        synchronized(lock) {
            if (generation.get() != token) return
            val phase = if (error.failure == UpdateFailure.CANCELLED) {
                UpdatePhase.Available(release)
            } else {
                UpdatePhase.Failed(error.failure, error.detail)
            }
            _state.update { it.copy(phase = phase) }
        }
    }

    fun cancelDownload() {
        synchronized(lock) {
            val phase = _state.value.phase
            beginWorkLocked()
            if (phase is UpdatePhase.Downloading) {
                _state.update { it.copy(phase = UpdatePhase.Available(phase.release)) }
            }
        }
    }

    /**
     * 交给系统安装：先做完整的包与证书策略校验，再按“允许未知来源”开关决定是打开系统设置
     * 还是直接拉起安装确认。用户从系统设置回来后可再次调用本方法。
     */
    fun install() {
        synchronized(lock) { installLocked() }
    }

    private fun installLocked() {
        val phase = _state.value.phase
        val release: UpdateRelease
        val path: String
        when (phase) {
            is UpdatePhase.ReadyToInstall -> {
                release = phase.release
                path = phase.filePath
            }
            is UpdatePhase.AwaitingInstallPermission -> {
                release = phase.release
                path = phase.filePath
            }
            else -> return
        }
        if (!supported) {
            setPhase(UpdatePhase.Failed(UpdateFailure.INSTALL_UNSUPPORTED, "当前安装不支持应用内更新"))
            return
        }
        val file = File(path)
        if (!file.isFile) {
            setPhase(UpdatePhase.Failed(UpdateFailure.STORAGE, "更新包已不存在，请重新下载"))
            return
        }
        val apk = inspectApk(file)
        if (apk == null) {
            setPhase(UpdatePhase.Failed(UpdateFailure.SIGNATURE_MISMATCH, "无法读取更新包信息"))
            return
        }
        when (val decision = UpdateInstallPolicy.evaluate(installed(), release, apk)) {
            is InstallDecision.Refused -> setPhase(UpdatePhase.Failed(decision.failure, decision.detail))
            InstallDecision.Installable -> {
                val permission = runCatching { gateway.canRequestPackageInstalls() }
                if (permission.isFailure) {
                    setPhase(UpdatePhase.Failed(UpdateFailure.INSTALL_PERMISSION, "无法读取系统安装权限"))
                    return
                }
                if (permission.getOrThrow() == false) {
                    setPhase(UpdatePhase.AwaitingInstallPermission(release, path))
                    if (runCatching { gateway.requestInstallPermission() }.isFailure) {
                        setPhase(UpdatePhase.Failed(UpdateFailure.INSTALL_PERMISSION, "无法打开此应用的系统权限设置"))
                    }
                    return
                }
                if (!gateway.launchInstaller(file)) {
                    setPhase(UpdatePhase.Failed(UpdateFailure.INSTALL_START_FAILED, "没有可用的系统安装程序"))
                } else {
                    setPhase(UpdatePhase.ReadyToInstall(release, path))
                }
            }
        }
    }

    /** 关闭失败提示或放弃当前候选，回到空闲状态。 */
    fun dismiss() {
        synchronized(lock) {
            beginWorkLocked()
            _state.update { it.copy(phase = UpdatePhase.Idle) }
        }
    }

    /** 安装后重新进入应用时刷新已安装信息。 */
    fun refreshInstalled() {
        synchronized(lock) {
            val identity = installed()
            _state.update {
                it.copy(
                    installedVersionName = identity.versionName,
                    installedVersionCode = identity.versionCode,
                    installedChannel = installedChannel(),
                )
            }
        }
    }

    private suspend fun runCheck(channel: UpdateChannel, token: Int) {
        val startedAt = clock()
        try {
            // 两步：先读发行索引确定 update.json 的固定资产地址，再读元数据。
            val indexPayload = withContext(ioDispatcher) {
                BoundedReader.readBytes(
                    transport.open(
                        ReleaseLocator.metadataUrl(channel),
                        assetRequest = false,
                        maxBytes = ReleaseIndex.MAX_BYTES,
                    ),
                    ReleaseIndex.MAX_BYTES,
                )
            }
            val index = ReleaseIndex.parse(indexPayload, channel)
            val metadataUrl = ReleaseIndex.updateUrl(index, channel)
            val metadataPayload = withContext(ioDispatcher) {
                BoundedReader.readBytes(
                    transport.open(metadataUrl, assetRequest = true, maxBytes = UpdateProtocol.MAX_MANIFEST_BYTES),
                    UpdateProtocol.MAX_MANIFEST_BYTES,
                )
            }
            val release = UpdateProtocol.parse(metadataPayload, channel)
            if (index.tag != release.tag) {
                throw UpdateException(UpdateFailure.INVALID_METADATA, "版本 Tag 与发行不一致")
            }
            ReleaseIndex.requireApk(index, release)
            // 检查结果与节流记录必须一起成功或一起丢弃。
            commitCheckResult(token, decide(release), startedAt, true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: UpdateException) {
            recordFailure(startedAt, error.failure, error.detail, token)
        } catch (error: Throwable) {
            recordFailure(startedAt, UpdateFailure.NETWORK, "检查更新失败", token)
        }
    }

    private fun decide(release: UpdateRelease): UpdatePhase {
        val current = installed()
        return when {
            release.versionCode > current.versionCode -> UpdatePhase.Available(release)
            release.channel == UpdateChannel.STABLE && installedChannel() == UpdateChannel.COMMIT ->
                UpdatePhase.WaitingForStable(release, current.versionCode)
            else -> UpdatePhase.UpToDate
        }
    }

    private fun recordFailure(startedAt: Long, failure: UpdateFailure, detail: String, token: Int) {
        val phase = if (failure == UpdateFailure.NOT_PUBLISHED) {
            UpdatePhase.NotPublished
        } else {
            UpdatePhase.Failed(failure, detail)
        }
        commitCheckResult(token, phase, startedAt, false)
    }

    /** 只有仍是当前代数时才提交：旧渠道的检查/订阅完成后不能改写新状态或节流。 */
    private fun commitCheckResult(token: Int, phase: UpdatePhase, startedAt: Long, succeeded: Boolean): Boolean =
        synchronized(lock) {
            if (generation.get() != token) return false
            automaticCheck = false
            settings.recordCheck(startedAt, succeeded)
            _state.update { it.copy(phase = phase, lastCheckedAtMillis = startedAt) }
            true
        }

    private fun beginWorkLocked(): Int {
        job?.cancel()
        job = null
        automaticCheck = false
        return generation.incrementAndGet()
    }

    private fun isCurrent(token: Int): Boolean = synchronized(lock) { generation.get() == token }

    private fun setPhase(phase: UpdatePhase, token: Int? = null) {
        synchronized(lock) {
            if (token != null && generation.get() != token) return
            _state.update { it.copy(phase = phase) }
        }
    }
}
