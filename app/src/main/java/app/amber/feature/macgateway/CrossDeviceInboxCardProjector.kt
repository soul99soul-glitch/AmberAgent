package app.amber.feature.macgateway

import app.amber.ai.ui.UIMessagePart
import app.amber.core.service.ConversationStore
import kotlin.uuid.Uuid
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Pure mapper & conversation materializer turning incoming cross-device inbox items
 * (approvals, handoffs, relay files) into persisted Contract §4 [UIMessagePart.CrossDeviceCard]s.
 */
object CrossDeviceInboxCardProjector {
    fun approvalCard(
        entry: CrossDeviceApprovalEntry,
        status: String = CrossDeviceUnifiedContract.CARD_STATUS_PENDING,
    ): UIMessagePart.CrossDeviceCard {
        val item = entry.item
        val sourceLabel = CrossDeviceWave2Contract.formatPlatformLabel(item.sourcePlatform)
            .takeIf { it != "其他设备" }
            ?: entry.gatewayName.ifBlank { "Mac" }
        val actionSummary = if (item.isAskUser) {
            item.question?.takeIf { it.isNotBlank() } ?: item.detail.ifBlank { "等待你的回答" }
        } else {
            item.detail.takeIf { it.isNotBlank() } ?: "等待确认操作"
        }
        return UIMessagePart.CrossDeviceCard(
            kind = CrossDeviceUnifiedContract.CARD_KIND_APPROVAL,
            cardId = "approval:${entry.slotRole.name}:${item.id}",
            sourceDeviceId = item.sourceDeviceId.orEmpty(),
            sourceDeviceName = sourceLabel,
            title = if (item.isAskUser) "来自 $sourceLabel 的提问" else "来自 $sourceLabel 的确认",
            status = status,
            createdAt = item.createdAtMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
            payload = buildJsonObject {
                put("requestId", item.id)
                put("actionSummary", actionSummary)
                put("riskLevel", item.riskLevel)
                put("highRisk", item.highRisk)
                put("requiresLocalApproval", item.requiresLocalApproval)
                put("mustApproveLocally", item.mustApproveLocally)
                put("isAskUser", item.isAskUser)
                item.expiresAtMs?.let { put("expiresAt", it) }
                item.sourcePlatform?.let { put("sourcePlatform", it) }
                if (!item.options.isNullOrEmpty()) {
                    put("options", JsonArray(item.options.map(::JsonPrimitive)))
                }
            },
        )
    }

    fun incomingHandoffCard(
        entry: CrossDeviceHandoffEntry,
        status: String = CrossDeviceUnifiedContract.CARD_STATUS_PENDING,
    ): UIMessagePart.CrossDeviceCard {
        val item = entry.item
        val messages = item.resolvedMessages()
        val sourceLabel = item.sourceLabel()
        return UIMessagePart.CrossDeviceCard(
            kind = CrossDeviceUnifiedContract.CARD_KIND_HANDOFF,
            cardId = "handoff:in:${item.id}",
            sourceDeviceId = item.sourceDeviceId,
            sourceDeviceName = sourceLabel,
            title = item.title?.takeIf { it.isNotBlank() } ?: "来自 $sourceLabel 的对话接力",
            status = status,
            createdAt = item.createdAtMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
            payload = buildJsonObject {
                put("handoffId", item.id)
                put("direction", "in")
                put("summary", item.summary)
                put("messageCount", messages.size)
                put("sourceDeviceName", sourceLabel)
                put("expiresAt", item.expiresAtMs)
                item.title?.let { put("title", it) }
                item.pendingTask?.let { put("pendingTask", it) }
                if (messages.isNotEmpty()) {
                    put(
                        "messages",
                        buildJsonArray {
                            messages.forEach { msg ->
                                add(
                                    buildJsonObject {
                                        put("role", msg.role)
                                        put("text", msg.text)
                                        put("attachments", buildJsonArray {
                                            msg.attachments.forEach { attachment ->
                                                add(buildJsonObject {
                                                    put("relayId", attachment.relayId)
                                                    put("mimeType", attachment.mimeType)
                                                    attachment.name?.let { put("name", it) }
                                                })
                                            }
                                        })
                                    },
                                )
                            }
                        },
                    )
                }
            },
        )
    }

    fun returnResultHandoffCard(
        entry: CrossDeviceHandoffEntry,
        downloadedAttachments: List<Triple<String, String, String>> = emptyList(), // (localUri, name, mimeType)
    ): UIMessagePart.CrossDeviceCard {
        val item = entry.item
        val sourceLabel = item.sourceLabel()
        val detail = buildString {
            if (item.summary.isNotBlank()) append(item.summary.trim())
            val msgs = item.resolvedMessages()
            if (msgs.isNotEmpty()) {
                val tailText = msgs.joinToString("\n\n") { m -> m.text.trim() }.trim()
                if (tailText.isNotBlank() && tailText != item.summary.trim()) {
                    if (isNotEmpty()) append("\n\n")
                    append(tailText)
                }
            }
        }.ifBlank { "${sourceLabel}已返回处理结果" }
        return UIMessagePart.CrossDeviceCard(
            kind = CrossDeviceUnifiedContract.CARD_KIND_RESULT,
            cardId = "handoff:result:${item.id}",
            sourceDeviceId = item.sourceDeviceId,
            sourceDeviceName = sourceLabel,
            title = item.title?.takeIf { it.isNotBlank() } ?: "来自 $sourceLabel 的处理结果",
            status = CrossDeviceUnifiedContract.CARD_STATUS_DONE,
            createdAt = item.createdAtMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
            payload = buildJsonObject {
                put("targetLabel", sourceLabel)
                put("summary", item.summary.ifBlank { detail.lineSequence().firstOrNull().orEmpty().take(240) })
                put("detailText", detail)
                put("handoffId", item.id)
                put(
                    "attachments",
                    buildJsonArray {
                        downloadedAttachments.forEach { (localUri, name, mime) ->
                            add(
                                buildJsonObject {
                                    put("localPath", localUri)
                                    put("name", name)
                                    put("mimeType", mime)
                                },
                            )
                        }
                    },
                )
            },
        )
    }

    fun incomingRelayFileCard(item: RelayItemMeta): UIMessagePart.CrossDeviceCard {
        val sourceLabel = item.sourceDeviceName.takeIf { it.isNotBlank() }
            ?: CrossDeviceWave2Contract.formatPlatformLabel(item.sourcePlatform)
        val name = item.filename?.takeIf { it.isNotBlank() }
            ?: if (item.kind == RelayContract.KIND_IMAGE) "图片.jpg" else "文件"
        return UIMessagePart.CrossDeviceCard(
            kind = CrossDeviceUnifiedContract.CARD_KIND_FILE,
            cardId = "file:${item.id}",
            sourceDeviceId = item.sourceDeviceId,
            sourceDeviceName = sourceLabel,
            title = name,
            status = CrossDeviceUnifiedContract.CARD_STATUS_DONE,
            createdAt = item.createdAtMs.takeIf { it > 0L } ?: System.currentTimeMillis(),
            payload = buildJsonObject {
                put("name", name)
                put("mimeType", item.mimeType)
                put("sizeBytes", item.byteSize)
                put("relayId", item.id)
            },
        )
    }

    suspend fun materializeIntoConversation(
        conversationStore: ConversationStore,
        conversationId: Uuid,
        approvals: List<CrossDeviceApprovalEntry>,
        handoffs: List<CrossDeviceHandoffEntry>,
        relayItems: List<RelayItemMeta>,
    ) {
        approvals.forEach { entry ->
            val host = if (entry.slotRole == GatewayEndpointRole.MAC) "mac" else "cloud"
            conversationStore.upsertCrossDeviceCard(
                conversationId = conversationId,
                card = approvalCard(entry),
                hostSource = host,
            )
        }
        handoffs.forEach { entry ->
            conversationStore.upsertCrossDeviceCard(
                conversationId = conversationId,
                card = incomingHandoffCard(entry),
            )
        }
        relayItems
            .filter { it.kind != RelayContract.KIND_CLIPBOARD }
            .forEach { item ->
                conversationStore.upsertCrossDeviceCard(
                    conversationId = conversationId,
                    card = incomingRelayFileCard(item),
                )
            }
    }
}
