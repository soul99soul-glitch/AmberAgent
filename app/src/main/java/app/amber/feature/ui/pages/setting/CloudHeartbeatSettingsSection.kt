package app.amber.feature.ui.pages.setting

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.amber.agent.R
import app.amber.feature.macgateway.CloudProactiveRestraintPatch
import app.amber.feature.macgateway.CloudProactiveRestraintSnapshot
import app.amber.feature.macgateway.MacGatewayException
import app.amber.feature.macgateway.MacGatewayRepository
import app.amber.feature.macgateway.ProactiveHeartbeatConfig
import app.amber.feature.ui.components.ui.Switch
import app.amber.feature.ui.components.ui.workspaceColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Self-contained Cloud Gateway settings section backed by `GET /v2/proactive/summary` and
 * sparse `PATCH /v2/proactive/restraint`.
 *
 * Gracefully hides itself when paired against an older cloud server that does not expose
 * `/v2/proactive/summary` (404 / unsupported).
 */
@Composable
internal fun CloudGatewayHeartbeatSettingsHost(
    repository: MacGatewayRepository,
    state: MacGatewayRepository.State,
) {
    val connection = state.connection ?: return
    val scope = rememberCoroutineScope()
    var snapshot by remember(connection.gatewayId, connection.deviceId, state.generation) {
        mutableStateOf<CloudProactiveRestraintSnapshot?>(null)
    }
    var unsupportedOnServer by remember(connection.gatewayId, connection.deviceId, state.generation) {
        mutableStateOf(false)
    }
    var busyKey by remember(connection.gatewayId, connection.deviceId, state.generation) {
        mutableStateOf<String?>(null)
    }
    var statusNotice by remember(connection.gatewayId, connection.deviceId, state.generation) {
        mutableStateOf<Pair<String, Boolean>?>(null)
    }
    var customIntervalDraft by remember(connection.gatewayId, connection.deviceId, state.generation) {
        mutableStateOf("")
    }
    var digsDraft by remember(connection.gatewayId, connection.deviceId, state.generation) {
        mutableStateOf(ProactiveHeartbeatConfig.DEFAULT_MAX_DIGS_PER_DAY.toString())
    }
    var tokensDraft by remember(connection.gatewayId, connection.deviceId, state.generation) {
        mutableStateOf(ProactiveHeartbeatConfig.DEFAULT_MAX_TOKENS_PER_DAY.toString())
    }
    var deliveriesDraft by remember(connection.gatewayId, connection.deviceId, state.generation) {
        mutableStateOf(ProactiveHeartbeatConfig.DEFAULT_MAX_DELIVERIES_PER_DAY.toString())
    }
    var intervalInvalid by remember(connection.gatewayId, connection.deviceId, state.generation) { mutableStateOf(false) }
    var limitsInvalid by remember(connection.gatewayId, connection.deviceId, state.generation) { mutableStateOf(false) }

    fun syncDrafts(next: CloudProactiveRestraintSnapshot, patch: CloudProactiveRestraintPatch? = null) {
        val previous = snapshot
        customIntervalDraft = ProactiveHeartbeatConfig.updatedDraft(
            customIntervalDraft, previous?.heartbeatIntervalMinutes, next.heartbeatIntervalMinutes,
            patch?.heartbeatIntervalMinutes, blankWhenOff = true,
        )
        digsDraft = ProactiveHeartbeatConfig.updatedDraft(
            digsDraft, previous?.heartbeatMaxDigsPerDay, next.heartbeatMaxDigsPerDay, patch?.heartbeatMaxDigsPerDay,
        )
        tokensDraft = ProactiveHeartbeatConfig.updatedDraft(
            tokensDraft, previous?.heartbeatMaxTokensPerDay, next.heartbeatMaxTokensPerDay, patch?.heartbeatMaxTokensPerDay,
        )
        deliveriesDraft = ProactiveHeartbeatConfig.updatedDraft(
            deliveriesDraft, previous?.heartbeatMaxDeliveriesPerDay, next.heartbeatMaxDeliveriesPerDay, patch?.heartbeatMaxDeliveriesPerDay,
        )
        snapshot = next
    }

    LaunchedEffect(connection.gatewayId, connection.deviceId, state.generation, state.reachable) {
        if (state.reachable == false) return@LaunchedEffect
        val client = repository.clientForPairing(connection.gatewayId, connection.deviceId, state.generation)
            ?: return@LaunchedEffect
        try {
            val summary = client.proactiveSummary()
            unsupportedOnServer = false
            syncDrafts(summary.restraint)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: MacGatewayException.NotFound) {
            unsupportedOnServer = true
            snapshot = null
        } catch (server: MacGatewayException.Server) {
            val msg = server.message.orEmpty().lowercase()
            if (msg.contains("not_supported") || msg.contains("unsupported") || msg.contains("http 501") || msg.contains("http 404")) {
                unsupportedOnServer = true
                snapshot = null
            }
        } catch (_: Exception) {
            // Keep hidden until reachable summary succeeds.
        }
    }

    val current = snapshot ?: return
    if (unsupportedOnServer) return

    val savedText = stringResource(R.string.proactive_center_saved)
    val unsupportedText = stringResource(R.string.proactive_center_error_unsupported)

    fun submitPatch(key: String, patch: CloudProactiveRestraintPatch) {
        if (busyKey != null) return
        val payload = ProactiveHeartbeatConfig.buildRestraintPatchPayload(patch)
        if (payload.isEmpty()) {
            statusNotice = savedText to false
            return
        }
        busyKey = key
        statusNotice = null
        scope.launch {
            try {
                val client = repository.clientForPairing(connection.gatewayId, connection.deviceId, state.generation)
                    ?: throw MacGatewayException.Unreachable()
                val updated = client.proactivePatchRestraint(patch)
                syncDrafts(updated, patch)
                statusNotice = savedText to false
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: MacGatewayException.NotFound) {
                unsupportedOnServer = true
            } catch (error: Exception) {
                val msg = error.message.orEmpty()
                val isUnsupported = msg.contains("unsupported", ignoreCase = true) ||
                    msg.contains("unknown_field", ignoreCase = true)
                statusNotice = (if (isUnsupported) unsupportedText else msg.ifBlank { unsupportedText }) to true
            } finally {
                busyKey = null
            }
        }
    }

    CloudHeartbeatSettingsCard(
        restraint = current,
        customIntervalDraft = customIntervalDraft,
        digsDraft = digsDraft,
        tokensDraft = tokensDraft,
        deliveriesDraft = deliveriesDraft,
        intervalValidationError = intervalInvalid,
        limitsValidationError = limitsInvalid,
        busy = busyKey != null,
        noticeText = statusNotice?.first,
        noticeIsError = statusNotice?.second == true,
        onSelectPresetInterval = { minutes ->
            intervalInvalid = false
            if (minutes != current.heartbeatIntervalMinutes) {
                submitPatch(
                    key = "interval",
                    patch = CloudProactiveRestraintPatch(heartbeatIntervalMinutes = minutes),
                )
            }
        },
        onCustomIntervalChanged = { value ->
            customIntervalDraft = value
            intervalInvalid = false
        },
        onApplyCustomInterval = {
            val parsed = customIntervalDraft.trim().toIntOrNull()
            if (parsed == null || !ProactiveHeartbeatConfig.isValidIntervalMinutes(parsed)) {
                intervalInvalid = true
            } else {
                intervalInvalid = false
                if (parsed != current.heartbeatIntervalMinutes) {
                    submitPatch(
                        key = "interval",
                        patch = CloudProactiveRestraintPatch(heartbeatIntervalMinutes = parsed),
                    )
                } else {
                    statusNotice = savedText to false
                }
            }
        },
        onDigsChanged = { digsDraft = it; limitsInvalid = false },
        onTokensChanged = { tokensDraft = it; limitsInvalid = false },
        onDeliveriesChanged = { deliveriesDraft = it; limitsInvalid = false },
        onSaveLimits = {
            val digs = digsDraft.trim().toIntOrNull()
            val tokens = tokensDraft.trim().toIntOrNull()
            val deliveries = deliveriesDraft.trim().toIntOrNull()
            if (digs == null || !ProactiveHeartbeatConfig.isValidMaxDigsPerDay(digs) ||
                tokens == null || !ProactiveHeartbeatConfig.isValidMaxTokensPerDay(tokens) ||
                deliveries == null || !ProactiveHeartbeatConfig.isValidMaxDeliveriesPerDay(deliveries)
            ) {
                limitsInvalid = true
            } else {
                limitsInvalid = false
                val patch = CloudProactiveRestraintPatch(
                    heartbeatMaxDigsPerDay = digs.takeIf { it != current.heartbeatMaxDigsPerDay },
                    heartbeatMaxTokensPerDay = tokens.takeIf { it != current.heartbeatMaxTokensPerDay },
                    heartbeatMaxDeliveriesPerDay = deliveries.takeIf { it != current.heartbeatMaxDeliveriesPerDay },
                )
                submitPatch(key = "limits", patch = patch)
            }
        },
        onAutoReactionToggle = { enabled ->
            if (enabled != current.autoReactionsEnabled) {
                submitPatch(
                    key = "autoReaction",
                    patch = CloudProactiveRestraintPatch(autoReactionsEnabled = enabled),
                )
            }
        },
    )
}

/**
 * Reusable Heartbeat interval, daily budget/usage, and Agent auto-reaction settings card
 * shared between Cloud Gateway Settings and Proactive Center.
 */
@Composable
internal fun CloudHeartbeatSettingsCard(
    restraint: CloudProactiveRestraintSnapshot,
    customIntervalDraft: String,
    digsDraft: String,
    tokensDraft: String,
    deliveriesDraft: String,
    intervalValidationError: Boolean,
    limitsValidationError: Boolean,
    busy: Boolean,
    heartbeatAvailable: Boolean = true,
    autoReactionAvailable: Boolean = true,
    noticeText: String? = null,
    noticeIsError: Boolean = false,
    onSelectPresetInterval: (Int) -> Unit,
    onCustomIntervalChanged: (String) -> Unit,
    onApplyCustomInterval: () -> Unit,
    onDigsChanged: (String) -> Unit,
    onTokensChanged: (String) -> Unit,
    onDeliveriesChanged: (String) -> Unit,
    onSaveLimits: () -> Unit,
    onAutoReactionToggle: (Boolean) -> Unit,
) {
    val showHeartbeat = heartbeatAvailable && restraint.supportsHeartbeat
    val autoReaction = restraint.autoReactionsEnabled.takeIf { autoReactionAvailable }
    if (!showHeartbeat && autoReaction == null) return
    val workspace = workspaceColors()
    val title = when {
        !showHeartbeat -> R.string.proactive_auto_reaction_title
        autoReaction == null -> R.string.proactive_heartbeat_section_only
        else -> R.string.proactive_heartbeat_section
    }
    ExperimentSectionCard(title = stringResource(title)) {
        if (!noticeText.isNullOrBlank()) {
            ExperimentNote(text = noticeText, error = noticeIsError)
        }

        if (!showHeartbeat) {
            AutoReactionSetting(requireNotNull(autoReaction), busy, onAutoReactionToggle)
            return@ExperimentSectionCard
        }

        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = stringResource(R.string.proactive_heartbeat_interval_title),
                style = MaterialTheme.typography.bodyLarge,
                color = workspace.ink,
            )
            Text(
                text = stringResource(R.string.proactive_heartbeat_interval_desc),
                style = MaterialTheme.typography.bodySmall,
                color = workspace.muted,
            )
        }

        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .testTag("proactive-heartbeat-presets"),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            ProactiveHeartbeatConfig.PRESET_INTERVAL_MINUTES.forEach { preset ->
                val label = when (preset) {
                    ProactiveHeartbeatConfig.INTERVAL_OFF ->
                        stringResource(R.string.proactive_heartbeat_off)
                    ProactiveHeartbeatConfig.RECOMMENDED_INTERVAL_MINUTES ->
                        stringResource(R.string.proactive_heartbeat_recommended, preset)
                    else ->
                        stringResource(R.string.proactive_heartbeat_minutes, preset)
                }
                FilterChip(
                    selected = restraint.heartbeatIntervalMinutes == preset,
                    enabled = !busy,
                    onClick = { onSelectPresetInterval(preset) },
                    label = { Text(label) },
                    modifier = Modifier.testTag("proactive-heartbeat-preset-$preset"),
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = customIntervalDraft,
                onValueChange = onCustomIntervalChanged,
                label = { Text(stringResource(R.string.proactive_heartbeat_custom_label)) },
                singleLine = true,
                enabled = !busy,
                isError = intervalValidationError,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier
                    .weight(1f)
                    .testTag("proactive-heartbeat-custom-input"),
            )
            OutlinedButton(
                onClick = onApplyCustomInterval,
                enabled = !busy,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("proactive-heartbeat-custom-apply"),
            ) {
                Text(stringResource(R.string.proactive_heartbeat_custom_apply))
            }
        }
        if (intervalValidationError) {
            ExperimentNote(text = stringResource(R.string.proactive_heartbeat_custom_invalid), error = true)
        }

        ExperimentDivider(startPadding = 0.dp)

        // Daily check / token / delivery limits + read-only today usage
        OutlinedTextField(
            value = digsDraft,
            onValueChange = onDigsChanged,
            label = { Text(stringResource(R.string.proactive_heartbeat_digs_label)) },
            supportingText = {
                Text(
                    stringResource(
                        R.string.proactive_heartbeat_digs_usage,
                        restraint.heartbeatDigsToday,
                        requireNotNull(restraint.heartbeatMaxDigsPerDay),
                    ),
                )
            },
            singleLine = true,
            enabled = !busy,
            isError = limitsValidationError,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("proactive-heartbeat-digs-input"),
        )

        OutlinedTextField(
            value = tokensDraft,
            onValueChange = onTokensChanged,
            label = { Text(stringResource(R.string.proactive_heartbeat_tokens_label)) },
            supportingText = {
                Text(
                    stringResource(
                        R.string.proactive_heartbeat_tokens_usage,
                        restraint.heartbeatTokensUsedToday,
                        requireNotNull(restraint.heartbeatMaxTokensPerDay),
                    ),
                )
            },
            singleLine = true,
            enabled = !busy,
            isError = limitsValidationError,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("proactive-heartbeat-tokens-input"),
        )

        OutlinedTextField(
            value = deliveriesDraft,
            onValueChange = onDeliveriesChanged,
            label = { Text(stringResource(R.string.proactive_heartbeat_deliveries_label)) },
            supportingText = {
                Text(
                    stringResource(
                        R.string.proactive_heartbeat_deliveries_usage,
                        restraint.heartbeatDeliveriesToday,
                        requireNotNull(restraint.heartbeatMaxDeliveriesPerDay),
                    ),
                )
            },
            singleLine = true,
            enabled = !busy,
            isError = limitsValidationError,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("proactive-heartbeat-deliveries-input"),
        )

        if (limitsValidationError) {
            ExperimentNote(text = stringResource(R.string.proactive_heartbeat_limits_invalid), error = true)
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            Button(
                onClick = onSaveLimits,
                enabled = !busy,
                modifier = Modifier
                    .heightIn(min = 48.dp)
                    .testTag("proactive-heartbeat-save-limits"),
            ) {
                Text(stringResource(R.string.proactive_heartbeat_save_limits))
            }
        }

        if (autoReaction != null) {
            ExperimentDivider(startPadding = 0.dp)
            AutoReactionSetting(autoReaction, busy, onAutoReactionToggle)
        }
    }
}

@Composable
private fun AutoReactionSetting(enabled: Boolean, busy: Boolean, onToggle: (Boolean) -> Unit) {
    val workspace = workspaceColors()
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = stringResource(R.string.proactive_auto_reaction_title),
                style = MaterialTheme.typography.bodyLarge,
                color = workspace.ink,
            )
            Text(
                text = stringResource(R.string.proactive_auto_reaction_desc),
                style = MaterialTheme.typography.bodySmall,
                color = workspace.muted,
            )
        }
        Switch(
            checked = enabled,
            enabled = !busy,
            onCheckedChange = onToggle,
            modifier = Modifier.testTag("proactive-auto-reaction-switch"),
        )
    }
}
