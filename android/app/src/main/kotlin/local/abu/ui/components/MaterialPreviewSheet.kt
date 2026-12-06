package local.abu.ui.components

import android.graphics.BitmapFactory
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import local.abu.data.Bot
import local.abu.data.ChatSessionInfo
import local.abu.data.DEFAULT_SESSION_ID
import local.abu.ui.model.BotsState
import local.abu.ui.model.FrozenRouteTarget
import local.abu.ui.model.MAX_TEXT_MATERIAL_CODE_POINTS
import local.abu.ui.model.MaterialSendSlot
import local.abu.ui.model.RouteBlockReason
import local.abu.ui.model.StagedMaterial
import local.abu.ui.model.chatMessageError
import local.abu.ui.model.evaluateRouteGate
import local.abu.ui.model.formatByteSize
import local.abu.ui.model.routeBlockUserMessage

internal data class MaterialPreviewUiState(
    val sourceLabel: String = "附件",
    val preparing: Boolean = false,
    val prepareError: String? = null,
    val staged: StagedMaterial? = null,
    val switchingPdfPage: Boolean = false,
    val targetBotId: String = "",
    val targetSessionId: String = DEFAULT_SESSION_ID,
    val sessions: List<ChatSessionInfo> = emptyList(),
    val loadingSessions: Boolean = false,
    val frozenTarget: FrozenRouteTarget? = null,
    val pendingSendSlot: MaterialSendSlot? = null,
    val serverModelChanged: Boolean = false,
    val prompt: String = "请帮我看看这份材料",
    val sending: Boolean = false,
    val sendError: String? = null,
    val showRefreshBotsAction: Boolean = false,
    /** Model id actually resolved for the target conversation (empty = server default). */
    val currentModelId: String? = null,
    /** Local selection generation of the preview target; stale generations must not send. */
    val targetGeneration: Long = 0,
    val routePreparing: Boolean = false,
)

internal fun materialConfirmButtonLabel(sending: Boolean, retrying: Boolean): String = when {
    sending -> "发送中…"
    retrying -> "重试发送"
    else -> "确认发送"
}

internal fun handoffConfirmButtonLabel(isMaterialHandoff: Boolean): String =
    if (isMaterialHandoff) "确认交接" else "派发协作"

/**
 * Full-screen in-window material preview rendered inside `AbuApp`'s `safeDrawingPadding()` container
 * so status bar, navigation bar, and IME insets are respected cleanly on narrow (320dp) / large-font screens.
 */
@Composable
internal fun MaterialPreviewScreen(
    ui: MaterialPreviewUiState,
    botsState: BotsState,
    onSelectBot: (String) -> Unit,
    onSelectSession: (String) -> Unit,
    onSelectPdfPage: (Int) -> Unit,
    onPromptChange: (String) -> Unit,
    onRefreshBots: () -> Unit,
    onAbandonRetrySlot: () -> Unit = {},
    onConfirmSend: () -> Unit,
    onCancel: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val keyboard = LocalSoftwareKeyboardController.current
    val bots = botsState.bots
    val targetBot: Bot? = bots.firstOrNull { it.id == ui.targetBotId } ?: bots.firstOrNull()
    val lockedByRetrySlot = ui.pendingSendSlot != null
    val routeBlock = evaluateRouteGate(
        frozen = ui.frozenTarget,
        bots = bots,
        models = botsState.models,
        requiresVision = ui.staged?.isVisual == true,
        serverModelChanged = ui.serverModelChanged,
        currentModelId = ui.currentModelId,
    )
    val routeBlockMessage = if (ui.routePreparing) {
        "正在加载目标会话的历史与模型，准备完成前不能发送。"
    } else {
        targetBot?.let {
            routeBlockUserMessage(routeBlock, ui.frozenTarget, it.name)
        } ?: if (ui.staged != null && !ui.preparing) "暂无可用目标角色，请刷新后重试。" else null
    }
    val promptError = remember(ui.prompt) { chatMessageError(ui.prompt) }
    var botMenuOpen by remember { mutableStateOf(false) }
    var sessionMenuOpen by remember { mutableStateOf(false) }

    val canSend = ui.staged != null &&
        !ui.routePreparing &&
        !ui.preparing &&
        !ui.switchingPdfPage &&
        !ui.sending &&
        targetBot != null &&
        promptError == null &&
        routeBlock == RouteBlockReason.NONE

    Column(Modifier.fillMaxSize().background(colors.background)) {
        // Compact pinned top bar, strictly below status bar via parent safeDrawingPadding().
        Row(
            Modifier
                .fillMaxWidth()
                .background(colors.surface)
                .padding(horizontal = 14.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                "发送材料预览",
                Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = colors.onSurface,
            )
            TextButton(
                enabled = !ui.sending,
                onClick = { keyboard?.hide(); onCancel() },
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            ) { Text("取消") }
        }
        HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant)

        // Clipped scrollable body so content never bleeds under the status bar or action bar when IME opens.
        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .clipToBounds()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when {
                ui.preparing -> {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = colors.surface,
                        border = BorderStroke(0.75.dp, colors.outlineVariant),
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                            Text(
                                "正在检查材料格式、大小并准备本地预览…",
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.onSurfaceVariant,
                            )
                        }
                    }
                }

                ui.prepareError != null -> {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = colors.errorContainer,
                    ) {
                        Column(
                            Modifier.fillMaxWidth().padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                "无法使用此材料",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.onErrorContainer,
                            )
                            Text(
                                ui.prepareError,
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onErrorContainer,
                            )
                        }
                    }
                }

                ui.staged != null -> {
                    // Section 1: Complete, non-truncated target role, session, and locked model.
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = colors.surface,
                        border = BorderStroke(0.75.dp, colors.outlineVariant),
                    ) {
                        Column(
                            Modifier.fillMaxWidth().padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                "发送目标",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.onSurface,
                            )

                            Box {
                                PreviewSelectRow(
                                    label = "目标角色",
                                    actionLabel = if (!lockedByRetrySlot && bots.size > 1) "切换 ▾" else null,
                                    enabled = !ui.sending && !lockedByRetrySlot && bots.isNotEmpty(),
                                    onClick = { botMenuOpen = true },
                                ) {
                                    if (targetBot != null) {
                                        Row(
                                            Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            BotAvatar(22.dp, avatar = targetBot.avatar)
                                            Text(
                                                targetBot.name,
                                                Modifier.weight(1f),
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = FontWeight.SemiBold,
                                                color = colors.onSurface,
                                            )
                                        }
                                    } else {
                                        Text(
                                            "正在加载角色列表…",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = colors.onSurfaceVariant,
                                        )
                                    }
                                }
                                DropdownMenu(
                                    expanded = botMenuOpen,
                                    onDismissRequest = { botMenuOpen = false },
                                ) {
                                    bots.forEach { candidate ->
                                        val m = botsState.modelFor(candidate.modelId)
                                        val cap = when {
                                            botsState.isModelUnavailable(candidate.modelId) -> "模型不可用"
                                            m != null -> if (m.vision) "${m.name} · 支持看图" else "${m.name} · 仅文字"
                                            candidate.modelId.isEmpty() -> "默认模型"
                                            else -> candidate.modelId
                                        }
                                        DropdownMenuItem(
                                            text = {
                                                Column {
                                                    Text(candidate.name, fontWeight = FontWeight.Medium)
                                                    Text(
                                                        cap,
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = colors.onSurfaceVariant,
                                                    )
                                                }
                                            },
                                            onClick = {
                                                botMenuOpen = false
                                                onSelectBot(candidate.id)
                                            },
                                        )
                                    }
                                }
                            }

                            val sessionOptions = ui.sessions.ifEmpty {
                                targetBot?.let {
                                    listOf(ChatSessionInfo(DEFAULT_SESSION_ID, it.id, "默认对话", "", ""))
                                }.orEmpty()
                            }
                            val selectedSessionTitle = sessionOptions
                                .firstOrNull { it.id == ui.targetSessionId }?.title
                                ?: if (ui.targetSessionId == DEFAULT_SESSION_ID) "默认对话" else ui.targetSessionId
                            Box {
                                PreviewSelectRow(
                                    label = "目标会话",
                                    actionLabel = if (!ui.loadingSessions && !lockedByRetrySlot && sessionOptions.size > 1) "切换 ▾" else null,
                                    enabled = !ui.loadingSessions && !ui.sending && !lockedByRetrySlot && sessionOptions.size > 1,
                                    onClick = { sessionMenuOpen = true },
                                ) {
                                    Text(
                                        if (ui.loadingSessions) "$selectedSessionTitle（刷新中…）"
                                        else selectedSessionTitle,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = colors.onSurface,
                                    )
                                }
                                DropdownMenu(
                                    expanded = sessionMenuOpen,
                                    onDismissRequest = { sessionMenuOpen = false },
                                ) {
                                    sessionOptions.forEach { sess ->
                                        DropdownMenuItem(
                                            text = { Text(sess.title) },
                                            onClick = {
                                                sessionMenuOpen = false
                                                onSelectSession(sess.id)
                                            },
                                        )
                                    }
                                }
                            }

                            // Dedicated wrapping model & route display (never truncated).
                            val displayedModel = ui.frozenTarget?.takeIf { it.botId == targetBot?.id }?.modelName
                                ?: targetBot?.let { botsState.modelDisplayName(it.modelId) }
                                ?: "未获取"
                            val modelCapText = ui.frozenTarget?.takeIf { it.botId == targetBot?.id }?.let {
                                if (it.vision) "支持看图" else "仅文字"
                            }
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = colors.surfaceVariant.copy(alpha = 0.5f),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    Text(
                                        "目标模型",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.onSurfaceVariant,
                                    )
                                    Text(
                                        if (modelCapText != null) "$displayedModel · $modelCapText" else displayedModel,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.Medium,
                                        color = colors.onSurface,
                                    )
                                    if (routeBlock == RouteBlockReason.NONE && ui.frozenTarget != null) {
                                        Text(
                                            "已锁定当前目标路由，确认前不会发送。",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colors.primary,
                                        )
                                    }
                                }
                            }

                            if (routeBlock != RouteBlockReason.NONE && routeBlockMessage != null) {
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = colors.errorContainer,
                                ) {
                                    Column(
                                        Modifier.fillMaxWidth().padding(10.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(
                                            routeBlockMessage,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = colors.onErrorContainer,
                                        )
                                        if (routeBlock != RouteBlockReason.VISION_UNSUPPORTED) {
                                            TextButton(
                                                enabled = !ui.sending && !botsState.busy && !botsState.modelsLoading,
                                                onClick = onRefreshBots,
                                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                            ) { Text("刷新目录并重新预览") }
                                        }
                                    }
                                }
                            }
                            if (lockedByRetrySlot) {
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = colors.secondaryContainer.copy(alpha = 0.65f),
                                ) {
                                    Column(
                                        Modifier.fillMaxWidth().padding(10.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Text(
                                            "重试将沿用原确认编号与已锁定路由，不会静默改路由。",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = colors.onSecondaryContainer,
                                        )
                                        TextButton(
                                            enabled = !ui.sending,
                                            onClick = onAbandonRetrySlot,
                                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                        ) { Text("改选目标") }
                                    }
                                }
                            }
                        }
                    }

                    // Section 2: Material preview with full wrapping filename & metadata.
                    MaterialCardPreview(
                        sourceLabel = ui.sourceLabel,
                        staged = ui.staged,
                        switchingPdfPage = ui.switchingPdfPage,
                        enabled = !ui.sending && !lockedByRetrySlot,
                        onSelectPdfPage = onSelectPdfPage,
                    )

                    // Section 3: Compact prompt input.
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = colors.surface,
                        border = BorderStroke(0.75.dp, colors.outlineVariant),
                    ) {
                        Column(
                            Modifier.fillMaxWidth().padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            val cp = ui.prompt.codePointCount(0, ui.prompt.length)
                            AbuTextField(
                                value = ui.prompt,
                                onValueChange = { incoming ->
                                    val count = incoming.codePointCount(0, incoming.length)
                                    onPromptChange(
                                        if (count <= 4500) incoming
                                        else incoming.substring(0, incoming.offsetByCodePoints(0, 4500)),
                                    )
                                },
                                label = "附言 / 问题",
                                placeholder = "例如：请帮我提取重点、整理要点…",
                                singleLine = false,
                                minLines = 1,
                                maxLines = 3,
                                enabled = !ui.sending && !lockedByRetrySlot,
                                isError = promptError != null && ui.prompt.isNotEmpty(),
                                supportingText = promptError ?: "$cp / 4000",
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }

                    ui.sendError?.let { err ->
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = colors.errorContainer,
                        ) {
                            Column(
                                Modifier.fillMaxWidth().padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    err,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onErrorContainer,
                                )
                                if (ui.showRefreshBotsAction) {
                                    TextButton(
                                        enabled = !ui.sending && !botsState.busy && !botsState.modelsLoading,
                                        onClick = onRefreshBots,
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                    ) { Text("刷新目录并重新预览") }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Pinned compact action bar with short, non-truncating labels ("取消" / "确认发送").
        HorizontalDivider(thickness = 0.5.dp, color = colors.outlineVariant)
        Row(
            Modifier
                .fillMaxWidth()
                .background(colors.surface)
                .padding(horizontal = 14.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedButton(
                onClick = { keyboard?.hide(); onCancel() },
                enabled = !ui.sending,
                shape = RoundedCornerShape(12.dp),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                modifier = Modifier.heightIn(min = 44.dp),
            ) { Text("取消") }
            Button(
                onClick = { keyboard?.hide(); onConfirmSend() },
                enabled = canSend,
                shape = RoundedCornerShape(12.dp),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                modifier = Modifier.weight(1f).heightIn(min = 44.dp),
            ) {
                Text(
                    materialConfirmButtonLabel(ui.sending, lockedByRetrySlot),
                    fontWeight = FontWeight.Medium,
                )
            }
        }
    }
}

@Composable
internal fun PreviewSelectRow(
    label: String,
    actionLabel: String? = null,
    enabled: Boolean = true,
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(12.dp)
    Surface(
        shape = shape,
        color = colors.background,
        border = BorderStroke(0.75.dp, colors.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .clickable(enabled = enabled, onClick = onClick),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    label,
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                )
                if (!actionLabel.isNullOrBlank()) {
                    Text(
                        actionLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (enabled) colors.primary else colors.onSurfaceVariant,
                    )
                }
            }
            content()
        }
    }
}

@Composable
private fun MaterialCardPreview(
    sourceLabel: String,
    staged: StagedMaterial,
    switchingPdfPage: Boolean,
    enabled: Boolean,
    onSelectPdfPage: (Int) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = colors.surface,
        border = BorderStroke(0.75.dp, colors.outlineVariant),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                "材料预览 · 来源：$sourceLabel",
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
            )
            when (staged) {
                is StagedMaterial.Text -> {
                    Text(
                        staged.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.onSurface,
                    )
                    Text(
                        "纯文本 · ${staged.codePoints}/$MAX_TEXT_MATERIAL_CODE_POINTS 字符",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.primary,
                    )
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = colors.surfaceVariant.copy(alpha = 0.65f),
                        modifier = Modifier.fillMaxWidth().heightIn(max = 120.dp),
                    ) {
                        Text(
                            staged.text,
                            Modifier
                                .verticalScroll(rememberScrollState())
                                .padding(10.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurface,
                        )
                    }
                }

                is StagedMaterial.Image -> {
                    Text(
                        staged.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.onSurface,
                    )
                    Text(
                        "图片 · ${staged.width}×${staged.height} · ${formatByteSize(staged.byteSize.toLong())}",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.primary,
                    )
                    PreviewBitmapBox(staged.previewBytes, staged.name)
                }

                is StagedMaterial.Pdf -> {
                    Text(
                        staged.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = colors.onSurface,
                    )
                    Text(
                        "PDF 共 ${staged.pageCount} 页 · ${formatByteSize(staged.fileBytes)} · 仅发送第 ${staged.selectedPageIndex + 1} 页转图（${staged.renderedPage.width}×${staged.renderedPage.height} · ${formatByteSize(staged.renderedPage.byteSize.toLong())}）",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.primary,
                    )
                    if (switchingPdfPage) {
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 18.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(10.dp))
                            Text("正在渲染所选页码…", style = MaterialTheme.typography.bodySmall)
                        }
                    } else {
                        PreviewBitmapBox(staged.renderedPage.previewBytes, staged.pageMaterialName)
                    }
                    if (staged.pageCount > 1) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            OutlinedButton(
                                enabled = enabled && !switchingPdfPage && staged.selectedPageIndex > 0,
                                onClick = { onSelectPdfPage(staged.selectedPageIndex - 1) },
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            ) { Text("上一页") }
                            OutlinedButton(
                                enabled = enabled && !switchingPdfPage && staged.selectedPageIndex < staged.pageCount - 1,
                                onClick = { onSelectPdfPage(staged.selectedPageIndex + 1) },
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            ) { Text("下一页") }
                            Text(
                                "第 ${staged.selectedPageIndex + 1} / ${staged.pageCount} 页",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.align(Alignment.CenterVertically),
                            )
                        }
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            for (p in 0 until staged.pageCount) {
                                val chosen = p == staged.selectedPageIndex
                                val chipShape = RoundedCornerShape(10.dp)
                                Box(
                                    Modifier
                                        .clip(chipShape)
                                        .background(if (chosen) colors.primaryContainer else colors.surfaceVariant.copy(alpha = 0.7f))
                                        .border(
                                            if (chosen) 1.dp else 0.5.dp,
                                            if (chosen) colors.primary else colors.outlineVariant,
                                            chipShape,
                                        )
                                        .clickable(enabled = enabled && !switchingPdfPage && !chosen) {
                                            onSelectPdfPage(p)
                                        }
                                        .padding(horizontal = 10.dp, vertical = 6.dp),
                                ) {
                                    Text(
                                        "第${p + 1}页",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = if (chosen) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (chosen) colors.onPrimaryContainer else colors.onSurface,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PreviewBitmapBox(bytes: ByteArray, description: String) {
    val colors = MaterialTheme.colorScheme
    val imageBitmap = remember(bytes) {
        runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap() }.getOrNull()
    }
    Box(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 90.dp, max = 180.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(colors.surfaceVariant.copy(alpha = 0.5f))
            .border(0.6.dp, colors.outlineVariant, RoundedCornerShape(12.dp)),
        contentAlignment = Alignment.Center,
    ) {
        if (imageBitmap != null) {
            Image(
                bitmap = imageBitmap,
                contentDescription = description,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxWidth().heightIn(max = 180.dp),
            )
        } else {
            Text(
                "图片预览已准备就绪",
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        }
    }
}
