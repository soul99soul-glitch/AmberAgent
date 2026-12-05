package app.amber.feature.macgateway

import app.amber.ai.ui.UIMessagePart
import app.amber.core.service.ConversationStore
import kotlin.uuid.Uuid
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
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

    fun composerMacTaskCard(cardId: String, device: DeviceCapabilitiesSnapshot, createdAtMs: Long) =
        UIMessagePart.CrossDeviceCard(
            kind = CrossDeviceUnifiedContract.CARD_KIND_RESULT,
            cardId = cardId,
            sourceDeviceId = device.deviceId,
            sourceDeviceName = device.deviceName.ifBlank { "Mac" },
            title = "交给 Mac",
            status = CrossDeviceUnifiedContract.CARD_STATUS_PENDING,
            createdAt = createdAtMs,
            payload = buildJsonObject { put("summary", "已发送，等待 Mac 回应") },
        )

    fun applyComposerMacReceipt(card: UIMessagePart.CrossDeviceCard, receipt: CrossDeviceCallReceipt): UIMessagePart.CrossDeviceCard? {
        if (card.status in setOf(CrossDeviceUnifiedContract.CARD_STATUS_DONE, CrossDeviceUnifiedContract.CARD_STATUS_FAILED)) return null
        val result = receipt.result as? JsonObject
        val acceptanceOnly = receipt.status == "accepted" ||
            ((result?.get("accepted") as? JsonPrimitive)?.booleanOrNull == true &&
                (result?.get("summary") as? JsonPrimitive)?.contentOrNull.isNullOrBlank())
        val status = when {
            acceptanceOnly -> CrossDeviceUnifiedContract.CARD_STATUS_RUNNING
            receipt.status in setOf("ok", CrossDeviceUnifiedContract.CALL_STATUS_COMPLETED) -> CrossDeviceUnifiedContract.CARD_STATUS_DONE
            receipt.status in setOf("error", CrossDeviceUnifiedContract.CALL_STATUS_FAILED) -> CrossDeviceUnifiedContract.CARD_STATUS_FAILED
            else -> return null
        }
        val summary = if (acceptanceOnly) "Mac 已接手"
        else (result?.get("summary") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: receipt.error?.message?.takeIf { it.isNotBlank() && !it.contains("HTTP", ignoreCase = true) }
            ?: if (status == CrossDeviceUnifiedContract.CARD_STATUS_DONE) "Mac 已完成任务" else "Mac 未能完成任务"
        return card.copy(
            title = if (acceptanceOnly) card.title else "Mac 执行结果",
            status = status,
            payload = buildJsonObject {
                put("summary", summary)
                (result?.get("detailText") as? JsonPrimitive)?.contentOrNull?.let { put("detailText", it) }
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

    /**
     * Builds the compact single-line expandable source marker persisted in the current conversation
     * when continuing an explicit handoff (Spec §4.1, zero Room schema changes).
     */
    fun continuedHandoffSourceCard(
        entry: CrossDeviceHandoffEntry,
        localAttachments: List<LocalContinuityAttachment> = emptyList(),
        nowMs: Long = System.currentTimeMillis(),
    ): UIMessagePart.CrossDeviceCard {
        val item = entry.item
        val sourceLabel = item.sourceLabel()
        val topic = item.continuity?.topicTitle?.takeIf { it.isNotBlank() }
            ?: item.title?.takeIf { it.isNotBlank() }
            .orEmpty()
        val summary = item.continuity?.whatJustHappened?.takeIf { it.isNotBlank() }
            ?: item.summary
        val openLoops = buildList {
            item.continuity?.openLoops.orEmpty().forEach { if (it.isNotBlank()) add(it) }
            item.pendingTask?.trim()?.takeIf { it.isNotEmpty() && it !in this }?.let(::add)
        }
        return UIMessagePart.CrossDeviceCard(
            kind = CrossDeviceUnifiedContract.CARD_KIND_HANDOFF,
            cardId = "handoff:continued:${item.id}",
            sourceDeviceId = item.sourceDeviceId,
            sourceDeviceName = sourceLabel,
            title = topic,
            status = CrossDeviceUnifiedContract.CARD_STATUS_DONE,
            createdAt = nowMs,
            payload = buildJsonObject {
                put("handoffId", item.id)
                put("continuityId", CrossDeviceContinuityRecord.handoffContinuityId(item.id))
                put("direction", "in")
                put("sourceDeviceName", sourceLabel)
                if (item.sourceDeviceId.isNotBlank()) put("sourceDeviceId", item.sourceDeviceId)
                (item.sourceConversationId ?: item.conversationId)?.takeIf { it.isNotBlank() }?.let {
                    put("sourceConversationId", it)
                }
                if (topic.isNotBlank()) put("topic", topic)
                if (summary.isNotBlank()) put("summary", summary)
                item.pendingTask?.takeIf { it.isNotBlank() }?.let { put("pendingTask", it) }
                if (openLoops.isNotEmpty()) {
                    put("openLoops", JsonArray(openLoops.map(::JsonPrimitive)))
                }
                if (localAttachments.isNotEmpty()) {
                    put(
                        "attachments",
                        buildJsonArray {
                            localAttachments.forEach { att ->
                                add(
                                    buildJsonObject {
                                        put("localPath", att.localPath)
                                        put("name", att.name)
                                        put("mimeType", att.mimeType)
                                    },
                                )
                            }
                        },
                    )
                }
            },
        )
    }

    /**
     * Builds the compact single-line expandable source marker persisted in the current conversation
     * when continuing a passive device checkpoint (Spec §4.1).
     */
    fun continuedCheckpointSourceCard(
        checkpoint: DeviceSessionCheckpoint,
        nowMs: Long = System.currentTimeMillis(),
    ): UIMessagePart.CrossDeviceCard {
        val sourceLabel = checkpoint.sourceLabel()
        val topic = checkpoint.continuity?.topicTitle?.takeIf { it.isNotBlank() }
            ?: checkpoint.title?.takeIf { it.isNotBlank() }
            .orEmpty()
        val summary = checkpoint.continuity?.whatJustHappened?.takeIf { it.isNotBlank() }
            ?: checkpoint.summary
        val openLoops = checkpoint.continuity?.openLoops.orEmpty().filter { it.isNotBlank() }
        return UIMessagePart.CrossDeviceCard(
            kind = CrossDeviceUnifiedContract.CARD_KIND_HANDOFF,
            cardId = "checkpoint:continued:${checkpoint.deviceId}:${checkpoint.updatedAtMs}",
            sourceDeviceId = checkpoint.deviceId,
            sourceDeviceName = sourceLabel,
            title = topic,
            status = CrossDeviceUnifiedContract.CARD_STATUS_DONE,
            createdAt = nowMs,
            payload = buildJsonObject {
                put("continuityId", CrossDeviceContinuityRecord.checkpointContinuityId(checkpoint))
                put("direction", "in")
                put("sourceDeviceName", sourceLabel)
                if (checkpoint.deviceId.isNotBlank()) put("sourceDeviceId", checkpoint.deviceId)
                checkpoint.conversationId?.takeIf { it.isNotBlank() }?.let { put("sourceConversationId", it) }
                if (topic.isNotBlank()) put("topic", topic)
                if (summary.isNotBlank()) put("summary", summary)
                if (openLoops.isNotEmpty()) {
                    put("openLoops", JsonArray(openLoops.map(::JsonPrimitive)))
                }
            },
        )
    }

    suspend fun materializeIntoConversation(
        conversationStore: ConversationStore,
        conversationId: Uuid,
        approvals: List<CrossDeviceApprovalEntry>,
        handoffs: List<CrossDeviceHandoffEntry> = emptyList(),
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
        // Spec §5.2: pending incoming handoffs are no longer projected as big timeline cards;
        // they auto-continue into the active conversation as a single-line source marker.
        @Suppress("UNUSED_EXPRESSION")
        handoffs
        relayItems
            .filterNot {
                it.kind == RelayContract.KIND_CLIPBOARD ||
                    RelayContract.isToolScreenImage(it.kind, it.mimeType, it.filename, it.textPreview)
            }
            .distinctBy { it.id }
            .forEach { item ->
                conversationStore.upsertCrossDeviceCard(
                    conversationId = conversationId,
                    card = incomingRelayFileCard(item),
                )
            }
    }
}
