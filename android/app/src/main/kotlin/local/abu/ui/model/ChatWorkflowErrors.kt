package local.abu.ui.model

import local.abu.data.ChatException

internal fun workflowChatErrorMessage(e: ChatException, fallback: String): String = when (e.code) {
    "vision_not_supported" -> "当前角色所选模型不支持图片识别，未将材料转交其他模型。请更换支持看图的角色或切换视觉模型。"
    "model_unavailable" -> "当前角色配置的模型已不可用，请在角色编辑中重新选择模型。"
    "material_model_changed" -> "角色模型配置已变更，请刷新角色信息后重新确认再发送。"
    "invalid_material" -> "材料格式、尺寸或大小不符合要求，请重新选择后再试。"
    "source_not_found" -> "引用的原消息已删除或不属于当前会话，请取消引用或刷新历史后重试。"
    "model_not_configured" -> "后台尚未配置可用模型，请检查服务端配置。"
    "unauthorized" -> "登录已失效或凭证无效，请重新登录。"
    else -> e.message?.takeIf { it.isNotBlank() } ?: fallback
}
