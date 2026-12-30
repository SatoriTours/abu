package local.abu.ui.components

/** A permission result can be delivered before the conversation is resumed. */
internal class ChatVoicePermission {
    enum class Result { Granted, Denied, Stopped }

    private var inFlight = false
    private var requestedOwner: Any? = null
    private var captureStopped = false
    private var result: Pair<Any, Result>? = null

    fun request(owner: Any): Boolean {
        if (inFlight) return false
        inFlight = true
        requestedOwner = owner
        captureStopped = false
        result = null
        return true
    }

    fun complete(granted: Boolean) {
        if (!inFlight) return
        inFlight = false
        result = requestedOwner?.let { owner ->
            owner to when {
                !granted -> Result.Denied
                captureStopped -> Result.Stopped
                else -> Result.Granted
            }
        }
        requestedOwner = null
    }

    fun take(owner: Any, resumed: Boolean): Result? {
        val pending = result ?: return null
        if (pending.first !== owner || !resumed) return null
        result = null
        return pending.second
    }

    fun stopCapture(owner: Any) {
        if (requestedOwner === owner) captureStopped = true
        if (result?.first === owner && result?.second == Result.Granted) result = owner to Result.Stopped
    }

    fun invalidate(owner: Any) {
        if (requestedOwner === owner) requestedOwner = null
        if (result?.first === owner) result = null
    }
}
