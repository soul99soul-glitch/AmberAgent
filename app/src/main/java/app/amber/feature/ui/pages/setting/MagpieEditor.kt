package app.amber.feature.ui.pages.setting

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.amber.ai.provider.ProviderSetting
import app.amber.ai.provider.magpie.Line
import app.amber.ai.provider.magpie.MagpieGateway
import app.amber.ai.provider.magpie.MagpieRoute
import app.amber.feature.ui.context.LocalToaster
import app.amber.feature.ui.pages.setting.components.ProviderCommandButton
import app.amber.feature.ui.pages.setting.components.ProviderLabeledField
import app.amber.feature.ui.pages.setting.components.ProviderSecretField
import app.amber.feature.ui.pages.setting.components.ProviderTextField
import app.amber.feature.ui.pages.setting.provider.ProviderSwitchRow
import com.dokar.sonner.ToastType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.koin.compose.koinInject

@Composable
internal fun MagpieEditor(
    vm: SettingVM,
    provider: ProviderSetting.OpenAI,
    route: MagpieRoute?,
    onSaved: (ProviderModelCandidates?) -> Unit,
) {
    val gateway = koinInject<MagpieGateway>()
    val scope = rememberCoroutineScope()
    val toaster = LocalToaster.current
    var draft by remember(provider.id) { mutableStateOf(provider) }
    var addresses by remember(provider.id) { mutableStateOf(route ?: MagpieRoute()) }
    var busy by remember { mutableStateOf(false) }

    fun save(test: Boolean) {
        val start = draft
        val urls = addresses
        val target = start.copy(name = start.name.trim(), apiKey = start.apiKey.trim())
        val config = try {
            require(target.name.isNotBlank()) { "请填写名称" }
            urls.normalized(target.apiKey)
        } catch (error: IllegalArgumentException) {
            toaster.show(error.message.orEmpty(), type = ToastType.Error)
            return
        }
        busy = true
        scope.launch {
            try {
                val ready = target.copy(baseUrl = config.baseUrl)
                val result = if (test) gateway.fetch(ready, config) else null
                if (draft != start || addresses != urls) return@launch
                vm.saveMagpie(ready, config, result?.models, adding = route == null)
                val message = if (result == null) "已保存" else {
                    val line = when (result.line) {
                        Line.PRIMARY -> "局域网主节点"
                        Line.BACKUP -> "局域网备节点"
                        Line.TUNNEL -> "公网隧道"
                    }
                    "已通过${line}获取 ${result.models.size} 个候选模型"
                }
                toaster.show(message, type = ToastType.Success)
                onSaved(result?.let { ProviderModelCandidates(ready.modelListRequestKey(), it.models) })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                val detail = error.message?.takeIf { it.matches(Regex("HTTP [0-9]{3}")) }
                toaster.show(detail ?: if (test) "同步失败，请检查地址和连接" else "保存失败", type = ToastType.Error)
            } finally {
                busy = false
            }
        }
    }

    Column(
        Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState())
            .padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
    ) {
        if (route != null) {
            ProviderSwitchRow("启用", draft.enabled, { draft = draft.copy(enabled = it) })
        }
        ProviderLabeledField("名称") {
            ProviderTextField(draft.name, { draft = draft.copy(name = it) })
        }
        ProviderLabeledField("Gateway Key") {
            ProviderSecretField(draft.apiKey, { draft = draft.copy(apiKey = it) })
        }
        ProviderLabeledField("局域网主地址") {
            ProviderTextField(addresses.lanPrimaryURL, { addresses = addresses.copy(lanPrimaryURL = it) },
                placeholder = "http://mac-mini.local:3425/v1", mono = true)
        }
        ProviderLabeledField("局域网备地址（可选）") {
            ProviderTextField(addresses.lanBackupURL, { addresses = addresses.copy(lanBackupURL = it) },
                placeholder = "http://mac.local:3425/v1", mono = true)
        }
        ProviderLabeledField("公网隧道地址（可选）") {
            ProviderTextField(addresses.publicTunnelURL, { addresses = addresses.copy(publicTunnelURL = it) },
                placeholder = "https://magpie.example.com/v1", mono = true)
        }
        ProviderCommandButton(
            text = if (busy) "处理中…" else "测试并拉取模型",
            onClick = { save(true) },
            enabled = !busy,
            accent = true,
            modifier = Modifier.fillMaxWidth().padding(top = 20.dp),
        )
        ProviderCommandButton(
            text = "保存", onClick = { save(false) }, enabled = !busy, plain = true,
            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
        )
    }
}
