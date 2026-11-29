package app.amber.feature.ui.components.ai

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.amber.ai.provider.ProviderSetting
import app.amber.feature.macgateway.CloudConfigurationCrypto
import app.amber.feature.macgateway.CloudConfigurationUiState
import app.amber.feature.macgateway.CloudDetailConfiguration
import app.amber.feature.macgateway.ExportableCloudModelOption
import app.amber.feature.macgateway.GatewayEndpointRole
import app.amber.feature.ui.theme.LocalAmberTokens
import app.amber.feature.ui.theme.LocalAmberType
import kotlinx.coroutines.launch

internal const val CLOUD_MODEL_LOADING_LABEL = "云端模型…"
internal const val CLOUD_MODEL_UNCONFIGURED_LABEL = "未配置云端模型"
internal const val MAC_MODEL_READONLY_LABEL = "Mac 端模型"

internal fun formatCloudActiveModelLabel(model: CloudDetailConfiguration.Model?): String? {
    val active = model ?: return null
    val provider = active.provider.trim()
    val modelId = active.modelId.trim()
    if (modelId.isEmpty()) return null
    return if (provider.isNotEmpty()) "$provider · $modelId" else modelId
}

internal fun resolveComposerModelButtonLabel(
    dialogueRole: GatewayEndpointRole?,
    cloudConfigState: CloudConfigurationUiState,
): String? = when (dialogueRole) {
    null -> null
    GatewayEndpointRole.MAC -> MAC_MODEL_READONLY_LABEL
    GatewayEndpointRole.CLOUD -> {
        formatCloudActiveModelLabel(cloudConfigState.configuration?.model)
            ?: if (cloudConfigState.loading) CLOUD_MODEL_LOADING_LABEL else CLOUD_MODEL_UNCONFIGURED_LABEL
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CloudModelPickerSheet(
    cloudConfigState: CloudConfigurationUiState,
    providers: List<ProviderSetting>,
    onRefresh: () -> Unit,
    onApply: suspend (provider: String, modelId: String, baseUrl: String, apiKey: String?) -> Result<CloudDetailConfiguration>,
    onDismiss: () -> Unit,
    onAppliedSuccess: (CloudDetailConfiguration) -> Unit,
) {
    val tokens = LocalAmberTokens.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()

    val activeConfig = cloudConfigState.configuration
    val activeModel = activeConfig?.model
    val supportedProviders = remember(activeConfig?.supportedModelProviders) {
        activeConfig?.supportedModelProviders
            ?.map { it.trim().lowercase() }
            ?.filter { it.isNotEmpty() }
            ?.ifEmpty { listOf("openai", "claude") }
            ?: listOf("openai", "claude")
    }
    val exportableOptions = remember(providers, supportedProviders) {
        CloudConfigurationCrypto.buildExportableModelOptions(providers, supportedProviders)
    }

    var selectedProvider by remember(activeModel?.provider, supportedProviders) {
        mutableStateOf(
            activeModel?.provider?.trim()?.lowercase()?.takeIf { it in supportedProviders }
                ?: supportedProviders.first(),
        )
    }
    var modelIdText by remember(activeModel?.modelId) {
        mutableStateOf(activeModel?.modelId.orEmpty())
    }
    var baseUrlText by remember(activeModel?.baseUrl) {
        mutableStateOf(activeModel?.baseUrl.orEmpty())
    }
    var apiKeyText by remember { mutableStateOf("") }
    var inlineError by remember(cloudConfigState.error) { mutableStateOf(cloudConfigState.error) }
    var submitting by remember { mutableStateOf(false) }

    val busy = cloudConfigState.saving || submitting

    fun submit(provider: String, modelId: String, baseUrl: String, apiKey: String?) {
        if (busy) return
        val trimmedModel = modelId.trim()
        if (trimmedModel.isEmpty()) {
            inlineError = "请输入 Model ID"
            return
        }
        val keyRequired = activeConfig?.credentials?.modelApiKey?.configured != true &&
            activeModel?.siwcConfigured != true
        if (keyRequired && apiKey.isNullOrBlank()) {
            inlineError = "云端尚未保存模型 API Key，请提供 API Key 或选择下方已配置的本地模型"
            return
        }
        inlineError = null
        submitting = true
        scope.launch {
            val result = onApply(provider.trim().lowercase(), trimmedModel, baseUrl.trim(), apiKey?.trim()?.takeIf { it.isNotEmpty() })
            submitting = false
            result.onSuccess { updated ->
                onAppliedSuccess(updated)
            }.onFailure { err ->
                inlineError = err.message ?: "更新云端模型失败"
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = { if (!busy) onDismiss() },
        sheetState = sheetState,
        containerColor = tokens.surface,
        contentColor = tokens.ink,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "云端模型",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = tokens.ink,
                    )
                    Text(
                        text = "仅更新云端配置，不改动本机对话模型",
                        style = LocalAmberType.current.meta,
                        color = tokens.ink3,
                    )
                }
                TextButton(
                    onClick = onRefresh,
                    enabled = !busy && !cloudConfigState.loading,
                ) {
                    Text(if (cloudConfigState.loading) "刷新中…" else "刷新")
                }
            }

            Surface(
                shape = RoundedCornerShape(14.dp),
                color = tokens.bg,
                border = BorderStroke(0.5.dp, tokens.line),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = formatCloudActiveModelLabel(activeModel)
                            ?: if (cloudConfigState.loading) CLOUD_MODEL_LOADING_LABEL else CLOUD_MODEL_UNCONFIGURED_LABEL,
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = tokens.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val credentialHint = when {
                        activeConfig == null && cloudConfigState.loading -> "正在读取云端配置…"
                        activeConfig == null -> "未读取到云端配置，可点击右上角刷新"
                        activeConfig.credentials.modelApiKey.configured -> "云端 API Key 已配置（rev ${activeConfig.revision}）"
                        activeModel?.siwcConfigured == true -> "云端使用 SIWC 凭证（rev ${activeConfig.revision}）"
                        else -> "云端未配置 API Key（rev ${activeConfig.revision}）"
                    }
                    Text(
                        text = credentialHint,
                        style = LocalAmberType.current.meta,
                        color = tokens.ink3,
                    )
                }
            }

            inlineError?.takeIf { it.isNotBlank() }?.let { message ->
                Text(
                    text = message,
                    style = LocalAmberType.current.secondary,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            if (exportableOptions.isNotEmpty()) {
                Text(
                    text = "从已配置模型一键切换",
                    style = LocalAmberType.current.secondary.copy(fontWeight = FontWeight.SemiBold),
                    color = tokens.ink2,
                )
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    exportableOptions.forEach { option ->
                        CloudExportableModelRow(
                            option = option,
                            selected = activeModel?.provider?.equals(option.providerKey, ignoreCase = true) == true &&
                                activeModel.modelId == option.modelId,
                            enabled = !busy,
                            onClick = {
                                selectedProvider = option.providerKey
                                modelIdText = option.modelId
                                baseUrlText = option.baseUrl
                                submit(
                                    provider = option.providerKey,
                                    modelId = option.modelId,
                                    baseUrl = option.baseUrl,
                                    apiKey = option.apiKey,
                                )
                            },
                        )
                    }
                }
                HorizontalDivider(color = tokens.line)
            }

            Text(
                text = "自定义云端模型",
                style = LocalAmberType.current.secondary.copy(fontWeight = FontWeight.SemiBold),
                color = tokens.ink2,
            )

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                supportedProviders.forEach { providerKey ->
                    FilterChip(
                        selected = selectedProvider == providerKey,
                        onClick = { if (!busy) selectedProvider = providerKey },
                        label = { Text(providerKey) },
                    )
                }
            }

            OutlinedTextField(
                value = modelIdText,
                onValueChange = { modelIdText = it },
                label = { Text("Model ID") },
                placeholder = { Text(if (selectedProvider == "claude") "claude-sonnet-4-5" else "gpt-5.4") },
                singleLine = true,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = baseUrlText,
                onValueChange = { baseUrlText = it },
                label = { Text("Base URL（可选）") },
                placeholder = {
                    Text(
                        if (selectedProvider == "claude") {
                            "https://api.anthropic.com/v1"
                        } else {
                            "https://api.openai.com/v1"
                        },
                    )
                },
                singleLine = true,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = apiKeyText,
                onValueChange = { apiKeyText = it },
                label = {
                    Text(
                        if (activeConfig?.credentials?.modelApiKey?.configured == true) {
                            "API Key（留空保持云端现有密钥）"
                        } else {
                            "API Key"
                        },
                    )
                },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            )

            Button(
                onClick = {
                    submit(
                        provider = selectedProvider,
                        modelId = modelIdText,
                        baseUrl = baseUrlText,
                        apiKey = apiKeyText,
                    )
                },
                enabled = !busy && modelIdText.isNotBlank(),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 44.dp),
            ) {
                if (busy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                } else {
                    Text("应用到云端")
                }
            }

            Spacer(Modifier.height(4.dp))
        }
    }
}

@Composable
private fun CloudExportableModelRow(
    option: ExportableCloudModelOption,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val tokens = LocalAmberTokens.current
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (selected) tokens.accent.copy(alpha = 0.10f) else tokens.bg,
        border = BorderStroke(
            width = if (selected) 1.dp else 0.5.dp,
            color = if (selected) tokens.accent else tokens.line,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = option.displayName,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = tokens.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "${option.providerKey} · ${option.modelId}",
                    style = LocalAmberType.current.meta,
                    color = tokens.ink3,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (selected) {
                Text(
                    text = "当前",
                    style = LocalAmberType.current.meta.copy(fontWeight = FontWeight.SemiBold),
                    color = tokens.accent,
                )
            }
        }
    }
}
