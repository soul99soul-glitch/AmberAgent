# 02 默认模型、语音模型与思考等级

**想换聊天模型，先在「设置 → 服务商」启用服务商，获取或添加模型，再选「默认模型」。** 切换影响后续请求，历史里仍可看到原模型。只想让打电话更快，优先调整「语音对话」和它的思考档位。使用极速语音时去「语音与朗读」检查实时引擎，见第 01 章。

## 在哪选，失效后用谁

| 平台 | 入口和聊天选择 | 语音及辅助任务 |
| --- | --- | --- |
| iOS | 设置 → 默认模型。先保证聊天模型能用 | 独立语音项须能解析到聊天模型，服务商匹配且通过配置检查。否则尝试当前聊天模型，两者都无效就没有可用目标 |
| macOS | 设置 → 服务商与模型 → 默认模型。点「辅助模型」展开各类任务。编辑服务商用 ⌘S 保存 | 优先有效的辅助配置，否则按所选服务商解析。没有独立视觉目标时不显示独立视觉等级 |
| Android | 设置 → 默认模型。按选中 ID 查聊天模型。出现 `No chat model configured` 时先补选 | 有通话标识时优先已启用的聊天类语音模型，否则回聊天。标题总结、聊天建议、压缩优先各自已启用的指定项 |
| 鸿蒙 | 设置 → 默认模型。助手指定 → 全局选择 → 服务商顺序中首个认证可用的聊天模型。精确指定的任务另行解析 | 标准语音和主动陪伴默认跟聊天。指定语音模型不可用就回聊天。标题、建议、压缩也可回本轮聊天 |
| 云端 amberd | 在已配对客户端的云端配置核对。路由器用本轮配置快照 | 执行任务的 Worker 有模型偏好就按该配置调用，配置被删会报「Agent 模型配置已移除」。无偏好才用默认客户端 |

云端代码缺省为 claude / claude-sonnet-4-5-20250929，主动深入检查（L2）另用 deepseek / deepseek-chat，Gemini 决策默认关。实际部署可覆盖。不能从手机当前模型或思考档位推断云端用量。配置解析时能回退，也不能保证请求报错后会自动换服务商重发。

## 思考等级为什么和我选的不同

1. **先看能力。** 模型没有推理能力时通常关闭或不显示选项。有明确支持列表时按列表。开关思考卡的展开只改显示。Mac 旧记录缺设置时默认折叠，自动展开默认开。
2. **再看任务。** iOS、Mac、Android 的语音默认跟随聊天，压缩与视觉默认关闭。语音已存档位失效时尝试跟随，跟随档仍不可用或辅助档位不支持时取最低支持档。选择最低时按 off、low、medium、high、xhigh、max、auto 顺序找，自动排最后。iOS 会保留原偏好，快速应答可另取关闭或最低。
3. **聊天的自动档。** 采用共享设置时，助手为自动先找模型组非自动值，再用模型默认。Android 和鸿蒙按系列推导时，支持推理的 GPT、Codex、o 加数字通常为中，DeepSeek 为高，其他为自动。Android 有按模型 ID 记忆等级的路径。
4. **按端核对。** Android 未声明等级时，GPT、Codex、o1/o3/o4 的任务档可为低、中、高、极高，DeepSeek 为关、高、最高，Gemini 3/4 还区分 Pro。鸿蒙的 DeepSeek 有关、高、最高，Claude 有自动、低、中、高、极高、最高，GPT、Codex、o1/o3/o4、grok-4.7 有低到极高，其余如 Kimi、GLM 可为关、自动。最终请求还要经过服务商适配。

鸿蒙只给语音、压缩和 OCR 展示任务思考档位。语音默认跟随，不支持就选最低，另外两项默认最低。自动标题和建议直接关闭思考，自动记忆提取默认自动。记忆提取模型可以跟随压缩再回聊天，Daydream 默认跟压缩，也可按记忆提取设置跟随。

## 看图、生成图片和线路

- 先判断要读图片里的字还是生成新图。聊天模型能看图时可直接处理。不能时，iOS 可用视觉模型先转文字，未指定可回当前聊天选择，但模型仍须具备能力。Android 要明确启用并选择支持图像的视觉模型。鸿蒙 OCR 也要独立可用。单改聊天模型不会补齐缺失的生图配置。Apple 端须明确指定生图目标，鸿蒙要求可用的 OpenAI 兼容生图模型。
- Magpie 在 iOS、macOS、Android 可设局域网主、备及公网隧道。探测主备各 **600 毫秒**，公网 **2.5 秒**，失败冷却 **30 秒**。iOS、Android 纯蜂窝时只用公网。探测时间不等于模型生成期限。鸿蒙按通用服务商配置，未提供同款专用双路选择。
- Android 到「设置 → 服务商 → Magpie」至少填一个地址，非回环需配置网关认证，公网用 HTTPS，地址统一到 /v1。成功偏好保持 30 秒，全部冷却仍可尝试，刷新模型列表会重新探测。仅在响应正文前遇到可换线错误（如 502、503、504）才换线。已有正文不重放，关闭该网关的常规生成重试，请求失败也不自动改用视觉重试。Apple 端探测遇 400、401、403、429 先查参数、认证或额度。

## 源码依据

- iOS `iosApp/iosApp/ModelDefaultsView.swift`、`iosApp/iosApp/Chat/Generation/ChatAuxiliaryGeneration.swift`、`iosApp/iosApp/IOSMagpieGatewayRouter.swift`
- macOS `macApp/AmberMac/Runtime/` 下 DesktopSettings.swift、DesktopModelConfiguration.swift、DesktopMagpieGatewayRouter.swift
- Android `core/settings/src/main/kotlin/app/amber/core/settings/` 下 PreferencesStore.kt、TaskModels.kt，`ai/src/main/java/app/amber/ai/provider/magpie/MagpieGateway.kt`
- 鸿蒙 `harmony/chat/src/main/ets/chat/reasoning_levels.ts`、`harmony/entry/src/main/ets/di/ProviderModelRuntime.ets`
- amberd `cloud-daemon/src/jvmMain/kotlin/app/amber/cloud/` 下 config/CloudDaemonConfig.kt、runtime/CloudAgentKernel.kt、orchestration/OrchestrationModelAdapters.kt
