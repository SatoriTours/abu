package local.abu.ui.model

import local.abu.data.Bot
import local.abu.data.RoleModel

/**
 * Immutable route snapshot frozen when the user previews a material upload or explicit handoff.
 * Sending or retrying must always use this frozen (modelId, destinationId) pair and never silently
 * substitute a newer route on click.
 */
internal data class FrozenRouteTarget(
    val botId: String,
    val botName: String,
    val modelId: String,
    val modelName: String,
    val vision: Boolean,
    val destinationId: String,
    val routingRevision: String = "",
) {
    val hasValidDestination: Boolean
        get() = destinationId.isNotBlank()
}

/**
 * Retry slot for a material send attempt. Keeps the exact confirmed message ID, model ID, and
 * destination fingerprint so a manual retry never silently switches to a newer route.
 */
internal data class MaterialSendSlot(
    val messageId: String,
    val prompt: String,
    val botId: String,
    val sessionId: String,
    val modelId: String,
    val destinationId: String,
    val routingRevision: String = "",
)

internal enum class RouteBlockReason {
    NONE,
    MISSING_DESTINATION,
    ROUTE_CHANGED,
    VISION_UNSUPPORTED,
    SERVER_MODEL_CHANGED,
}

/**
 * Freezes the target bot's currently displayed model and opaque `destinationId` (including the
 * default model with `modelId == ""`). Returns null when the bot, model catalog entry, or route
 * fingerprint is unavailable.
 */
internal fun freezeRouteTarget(
    botId: String,
    bots: List<Bot>,
    models: List<RoleModel>,
    modelId: String? = null,
): FrozenRouteTarget? {
    val bot = bots.firstOrNull { it.id == botId } ?: return null
    val effectiveId = modelId ?: bot.modelId
    val model = models.firstOrNull { it.id == effectiveId } ?: return null
    if (model.destinationId.isBlank()) return null
    return FrozenRouteTarget(
        botId = bot.id,
        botName = bot.name,
        modelId = effectiveId,
        modelName = model.name,
        vision = model.vision,
        destinationId = model.destinationId,
    )
}

/**
 * Evaluates whether sending against [frozen] is permitted under the current catalog.
 * Blocks on missing destination fingerprint, model/route drift (even when model ID and display name
 * remain identical), missing vision capability, or server-reported `material_model_changed`.
 */
internal fun evaluateRouteGate(
    frozen: FrozenRouteTarget?,
    bots: List<Bot>,
    models: List<RoleModel>,
    requiresVision: Boolean,
    serverModelChanged: Boolean = false,
    currentModelId: String? = null,
): RouteBlockReason {
    if (serverModelChanged) return RouteBlockReason.SERVER_MODEL_CHANGED
    if (frozen == null || !frozen.hasValidDestination) return RouteBlockReason.MISSING_DESTINATION
    val liveBot = bots.firstOrNull { it.id == frozen.botId } ?: return RouteBlockReason.ROUTE_CHANGED
    val effectiveId = currentModelId ?: liveBot.modelId
    if (effectiveId != frozen.modelId) return RouteBlockReason.ROUTE_CHANGED
    val liveModel = models.firstOrNull { it.id == effectiveId } ?: return RouteBlockReason.ROUTE_CHANGED
    if (liveModel.destinationId.isBlank() || liveModel.destinationId != frozen.destinationId) {
        return RouteBlockReason.ROUTE_CHANGED
    }
    if (requiresVision && !frozen.vision) return RouteBlockReason.VISION_UNSUPPORTED
    return RouteBlockReason.NONE
}

internal fun routeBlockUserMessage(
    reason: RouteBlockReason,
    frozen: FrozenRouteTarget?,
    targetBotName: String,
): String? = when (reason) {
    RouteBlockReason.NONE -> null
    RouteBlockReason.MISSING_DESTINATION ->
        "「$targetBotName」的模型目录尚未就绪或缺少路由指纹，暂不能发送。请刷新模型目录并重新预览确认。"
    RouteBlockReason.ROUTE_CHANGED ->
        "「$targetBotName」的模型或实际路由已发生变化（即使名称和编号相同也可能已切换路由），已拦截发送。请刷新目录并重新预览确认。"
    RouteBlockReason.SERVER_MODEL_CHANGED ->
        "服务端检测到目标模型或路由已变更，未自动重发。请刷新角色与模型目录并重新预览确认。"
    RouteBlockReason.VISION_UNSUPPORTED -> {
        val modelLabel = frozen?.modelName?.takeIf { it.isNotBlank() } ?: "当前模型"
        "「$targetBotName」所选模型「$modelLabel」不支持图片识别，不会静默转交其他模型。请更换支持看图的角色或切换视觉模型。"
    }
}
