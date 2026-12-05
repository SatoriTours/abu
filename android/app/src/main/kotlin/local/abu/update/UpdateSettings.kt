package local.abu.update

/** 持久化抽象，测试用内存实现，应用内用 SharedPreferences。 */
interface UpdatePreferenceStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String?)
}

data class UpdatePreferences(
    val channel: UpdateChannel,
    val autoCheck: Boolean,
    val lastCheckAtMillis: Long?,
    val lastCheckSucceeded: Boolean?,
    val consecutiveFailures: Int,
)

/** 渠道与自动检查设置；渠道切换立即生效并持久化。 */
class UpdateSettings(
    private val store: UpdatePreferenceStore,
    private val defaultChannel: UpdateChannel = UpdateChannel.STABLE,
) {
    fun load(): UpdatePreferences = UpdatePreferences(
        channel = UpdateChannel.fromKey(store.getString(KEY_CHANNEL)) ?: defaultChannel,
        autoCheck = store.getString(KEY_AUTO_CHECK) != "false",
        lastCheckAtMillis = store.getString(KEY_LAST_CHECK_AT)?.toLongOrNull(),
        lastCheckSucceeded = store.getString(KEY_LAST_CHECK_OK)?.let { it == "true" },
        consecutiveFailures = store.getString(KEY_FAILURES)?.toIntOrNull()?.coerceAtLeast(0) ?: 0,
    )

    fun saveChannel(channel: UpdateChannel) {
        store.putString(KEY_CHANNEL, channel.key)
    }

    fun saveAutoCheck(enabled: Boolean) {
        store.putString(KEY_AUTO_CHECK, if (enabled) "true" else "false")
    }

    /** 记录一次检查结果：失败次数用于有界退避，手动检查不受它限制。 */
    fun recordCheck(nowMillis: Long, succeeded: Boolean): UpdatePreferences {
        val current = load()
        val failures = if (succeeded) 0 else (current.consecutiveFailures + 1).coerceAtMost(MAX_FAILURE_COUNT)
        store.putString(KEY_LAST_CHECK_AT, nowMillis.toString())
        store.putString(KEY_LAST_CHECK_OK, if (succeeded) "true" else "false")
        store.putString(KEY_FAILURES, failures.toString())
        return load()
    }

    private companion object {
        const val KEY_CHANNEL = "update.channel"
        const val KEY_AUTO_CHECK = "update.auto_check"
        const val KEY_LAST_CHECK_AT = "update.last_check_at"
        const val KEY_LAST_CHECK_OK = "update.last_check_ok"
        const val KEY_FAILURES = "update.failures"
        const val MAX_FAILURE_COUNT = 8
    }
}

/** 前台自动检查的节流：成功间隔固定，失败做有界退避，手动检查不受限制。 */
object AutoCheckGate {
    const val SUCCESS_INTERVAL_MILLIS = 6L * 60 * 60 * 1000
    const val FAILURE_BASE_MILLIS = 15L * 60 * 1000
    const val FAILURE_MAX_MILLIS = 2L * 60 * 60 * 1000

    fun intervalMillis(preferences: UpdatePreferences): Long {
        if (preferences.lastCheckSucceeded != false) return SUCCESS_INTERVAL_MILLIS
        val failures = preferences.consecutiveFailures.coerceIn(1, 8)
        var interval = FAILURE_BASE_MILLIS
        repeat(failures - 1) { interval *= 2 }
        return interval.coerceAtMost(FAILURE_MAX_MILLIS)
    }

    fun due(nowMillis: Long, preferences: UpdatePreferences): Boolean {
        val last = preferences.lastCheckAtMillis ?: return true
        val elapsed = nowMillis - last
        if (elapsed < 0) return true
        return elapsed >= intervalMillis(preferences)
    }
}
