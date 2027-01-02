# 02 默认模型、语音模型与思考等级

**想换聊天模型，先在「设置 → 服务商」启用服务商并获取或添加模型，再到「默认模型」选择。** 切换仅影响后续新请求，历史消息仍保留原模型标记。若只想让语音通话更快，优先调整「语音对话」及其思考档位；使用极速语音时请前往「语音与朗读」检查实时引擎（见第 01 章）。

## 默认模型入口与失效回退

Mac 在「服务商与模型」中可按模型设置类型（聊天、生图、嵌入，⌘S 保存），未手动指定时按模型 ID 推断，默认为聊天。「默认模型 → 辅助模型 → 图片生成」仅列出已启用的生图模型，列表为空时需先标记类型并启用；其余辅助槽仅列聊天模型，不列嵌入模型。

| 平台 | 入口与聊天模型选择 | 语音与辅助任务回退规则 |
| --- | --- | --- |
| iOS | 设置 → 默认模型，须先保证默认聊天模型可用 | 独立语音模型须能解析到有效聊天模型且服务商与配置校验通过，否则回退当前聊天模型；两者都无效则无可用目标 |
| macOS | 设置 → 服务商与模型 → 默认模型，点「辅助模型」展开各类任务 | 优先使用有效辅助配置，否则按所选服务商解析；未单选视觉模型时隐藏独立视觉思考等级 |
| Android | 设置 → 默认模型，按选中 ID 查询聊天模型；报 `No chat model configured` 时先补选 | 通话场景优先使用已启用的聊天类语音模型，否则回退默认聊天；标题总结、建议和上下文压缩优先各自已启用的指定项 |
| 鸿蒙 | 设置 → 默认模型，按「助手指定 → 全局选择 → 服务商顺序首个认证可用聊天模型」解析；精确指定的任务另算 | 标准语音和主动陪伴默认跟随聊天，指定语音不可用时回退聊天；标题、建议和压缩也可回退本轮聊天 |
| 云端 amberd | 在已配对客户端的云端配置查看；路由器按本轮配置快照路由 | Worker 优先使用自身模型偏好，配置被移除会报「Agent 模型配置已移除」，无偏好时用默认客户端。代码默认 `claude/claude-sonnet-4-5-20250929`，L2 深入检查用 `deepseek/deepseek-chat`，Gemini 决策默认关（以实际部署为准） |

**自动化模型**：iOS「辅助任务」负责手机操控与网页任务，Mac 负责桌面操作，默认跟随聊天模型，并支持单独配置思考等级。在操作、观察或重新规划阶段可能将对话与画面发给所选服务商。遇到模型失效、媒体不兼容、超出上下文窗口或 iOS 工具预算耗尽时自动回退聊天模型；首轮理解、新消息、深度纠偏与最终总结始终使用聊天模型。快速判断模型独立配置，不与自动化模型混用。

**审批模型（仅 macOS）**：位于「默认模型 → 辅助模型 → 审批模型」，用于 Mac 无人值守「代我审批」，默认跟随本次运行的模型（定时任务模型或默认聊天模型、自主运行模型），支持可选思考等级。另选不同服务商时，待审工具参数会发送给该服务商；iOS、Android 与鸿蒙无此选项。

## 思考等级

未知聊天模型默认视为支持工具调用与思考能力，手动能力开关优先级更高；在 iOS 与 Mac 关闭某模型的工具开关后，自动化模型列表会隐藏该模型。

1. **按模型能力与家族范围**：模型无推理能力时通常关闭或不展示选项；有明确支持列表时按列表约束。
   - Kimi `k3.2-flash` 支持 1M 上下文、图片与视频，仅支持 `low / high / max`（默认 `high`）。
   - Gemini 4 Neon / Hydrogen 最高 `xhigh`，Carbon / Argon 最高 `high`。GPT-6.1 Terra 可关闭，GPT-6.2 Astra / Sol 与 6.3 Astra 最低 `low`。
   - Claude 5.5 / 5.6、Fable 5.2、MiniMax M4、Step-5 最高 `max`。GLM-5.4 可选 `low / high / max`；Qwen4-Max 可关闭或选 `low / high / xhigh`。
2. **按任务默认与回退顺序**：iOS、Mac、Android 的语音默认跟随聊天，压缩与视觉默认关闭。语音存档档位失效时尝试跟随聊天，若跟随档或辅助任务档位不被支持，则取模型支持的最低档（顺序为 `off → low → medium → high → xhigh → max → auto`）。iOS 保留用户原偏好，快速应答可单独取关闭或最低档。
3. **自动档与按端差异**：共享设置下选择自动档时，先取模型组非自动配置，再取模型默认；Android 支持按模型 ID 记忆思考等级。Android 与鸿蒙的 DeepSeek 可选关、高、最高。思考卡片开关仅影响界面展示，Mac 旧记录默认折叠、自动展开默认开启。
4. **鸿蒙任务思考档位**：仅语音、压缩和 OCR 显示思考档位；语音默认跟随（不支持时取最低），压缩与 OCR 默认最低。标题与建议直接关闭思考，记忆提取默认自动，可跟随压缩再回退聊天；Daydream 默认跟随压缩，也可改跟记忆提取。

## 对话生图与改图

在 Mac 本机主助手对话中使用生图能力，需开启工具并启用图片生成插件。

- `generate_image` v2 必传 `prompt`，`count` 支持 1–4 张（默认 1），可选 `aspect_ratio`（如 `16:9`）、`resolution`（`1K / 2K / 4K`），`model` 可临时指定已启用的生图模型 ID（仅本次生效）。
- `reference_images` 数组逐图标注参考来源，例如 Apple 端可传 `{"source":"attached:1","label":"人物"}`（`attached:N` 从 1 起算），Android 与鸿蒙逐张传图片 URI，切勿粘贴 base64。
- 快捷引用：`all_attached` 取本条全部附图（Android、鸿蒙取最近含图消息），`latest_generated` 续改上一批最后一张生成图。Apple 端可用 `files[].url` 指定某张历史生成图，`latest` 指最近用户图。`persona` 引用角色形象图：iOS 与 Android 须已启用角色图，鸿蒙使用静态头像，Mac 请直接附图。
- **厂商上限**：Google 原生 Nano Banana 3 / 2.1 支持多图参考改图，最多 14 张参考图；百炼 `qwen-image-3.5` 最多 10 张，单张本地图片不超过 10 MB，旧共享域名会被拦截，须改用第 01 章所述专属地址，请求 4K 会降至 2K（以回执 `actual_resolution` 为准）。
- **生图回传主模型**：四端视觉主模型在最近两轮用户消息内合计最多接收 4 张预览图，长边不超过 1024px，原始 JPEG 单张不超过 512 KiB；Android 经三档压缩后仍超限则跳过，鸿蒙在通话或密集看屏时仅取本轮最近一次生图。预览仅随请求发送，不写入会话库；纯文本主模型仅收到回执与引用（鸿蒙可附文字描述），不可声称自己看过图片。

## 识图与 Magpie 线路

主模型不具备视觉能力时，iOS 由视觉模型转写为文字，Android 需明确启用并选择看图模型，鸿蒙需配置可用 OCR。

- **Magpie 双路探测**：iOS、macOS 和 Android 支持配置局域网主地址、备地址与公网隧道。局域网主备探测超时各 **600 毫秒**，公网隧道 **2.5 秒**，失败冷却 **30 秒**；探测时长不限制实际模型生成时长。iOS 和 Android 在纯蜂窝网络下只走公网。鸿蒙按通用服务商配置，无同款专用双路。Apple 端探测遇到 400、401、403、429 时应先排查参数、认证或额度。
- **Android 专有约束**：在「设置 → 服务商 → Magpie」至少填写一个地址，非回环地址须配置网关认证，公网须使用 HTTPS，地址统一规范至 `/v1`。成功线路优先保持 30 秒，全部冷却后仍可尝试，刷新模型列表会触发重新探测。仅在尚未输出正文前遇到 502、503、504 等可换线错误才切线；已有正文禁止重放，同时关闭常规生成重试且失败不自动改走视觉重试。

## 快速判断与界面操控

iOS 在「运行环境 → 快速判断模型」、Mac 在「服务商与模型 → 桌面操作决策」选择供应商：百炼（`decision-model`，单次最多 16 题、最多 1 张授权截图）或 Gemini（默认 `gemini-decision-2`，可选 `1`）。不同供应商密钥独立保存，留空地址使用默认值，百炼可复用语音业务空间。iOS 遇 Gemini 400 可先用「测试连接」核对模型 ID。

### iPhone 操作主导

在「本机手机控制 → 操作主导」切换，默认「主 LLM 为主」。改用「决策模型为主」需同时具备有效决策模型、密钥、`phoneActions`、任务文本与界面文字授权；缺项、认证暂停或冷却期间自动回退主 LLM，同时保留用户偏好（配对与喊停见第 06 章）。

- `phone_run_goal` 可在已授权打开的应用内跨页推进，默认 20 步，硬上限 30 步、180 秒。主 LLM 需结合画面、下一步与阻碍核实 `goal_reached`；独立复核需开启 `phoneVerification`。`text_slots` 最多 4 项非敏感文本，输入后立即移除；遇停滞、缺输入或阻碍即交回主模型。
- `subgoals` 提供 1–30 个有序单动作（与 `steps / actions` 互斥），未知动作写明 `completion`。条件已满足但目标未发生预期变化时保留进度交回；完整界面树下可本地点击唯一低风险按钮。`forbidden_labels` 限 32 项（含子标题），`forbidden_actions` 可禁 `tap`（含弹窗）、`type`、`swipe`；关键提交动作交主模型处理。
- 安全获权时，稀疏或重名页面可附 896px 编号截图，稠密页面按需补发一次。新版 Runner 通过 `/amber/act` 合并执行操作并取回界面，旧版分步执行。

### Mac 桌面操作

在「连接与权限 → 权限」开启辅助功能，截图需额外开启屏幕录制，急停缺权限时开启输入监控；普通聊天调用须已授权并开启工具。

- `mac_ui_snapshot` 读取前台窗口（Amber 在最前时取下层窗口，可退回主屏）；无控件树时按权限截图，`image=false` 可显式禁用。画面与控件可能发送给模型，自绘界面或敏感内容需注意授权边界。
- `mac_ui_act` 除启动应用外均须传入最新 `snapshot_id`。聚焦动作可切换窗口，其他动作可核对 `bundle_id` 与 `window_id`（字符串或正整数）。启动应用最多等 3.5 秒绑定最前普通窗口，跨进程须唯一实例且焦点根稳定 120 毫秒。支持快捷键、非安全输入框覆写、菜单与只读等待，操作后等界面静默 120 毫秒（最长 1.5 秒）。
- 控件遍历不完整会返回 `traversal_incomplete=true` 与 `mask_coverage=partial` 并禁止截图；`redacted` 表示需遮敏，`blocked` 表示无法安全供图。控件可附非敏感静态值（如 `value="42"`）。单步 `status=dispatched` 后的 `verification=verified` 仅表示同窗同名控件值变化，仍须核对整体目标；`unverified` 不代表失败或遮敏，应先重新观察切勿盲目重放。
- `mac_ui_run` 上限 20 步、180 秒；本机可按窗口 ID 切回，切窗自动重绑。决策模式默认 `off`（不向决策模型发送任务、控件或遮罩图），`shadow` 仅请求不采纳答案；远端调用、`off`、`shadow` 或缺密钥时须传入 1–12 步，可回传原画面；本机 `active` 且获准发控件时可直接执行或接续决策。
- 同窗、同阶段、同策略因同一原因失败 2 次自动换策略；第 3 次、重用耗尽策略或累计 4 次无进展即停止。纯参数错误不计入失败次数，保留当前快照供核对 `field` 与 `failed_predicate`。遇新弹窗或派发结果未核实即交回勿重放；撤权、用户取消或进入安全输入态立刻停止。
- **权限与急停**：本机完全托管且关闭风控时自动执行已授权动作及明确要求的提交；谨慎模式或远端 L3 仍须批准，密码与系统授权始终由本人处理。执行或等待启动期间按 `Esc` 或在 150 毫秒内移动鼠标 ≥48 点可急停；已发出的输入不可撤销，结果不明时先观察核对。手机端调用 `mac_run_task` 须 Mac 授权远程任务与屏幕画面（仅看屏不含操作），高风险批准须独立设备前台生物验证，旧端缺证明时到 Mac 本机处理。

### 助手自控

通过 `app_config` 可读写：`models.automation`（自动化模型）、iOS `reasoning.automation`、Mac `automationThinking`；`jev.apiStyle` 选择快速判断供应商，`jev.endpoint` 修改接口地址。`settings` 下 iOS 可改 `phoneControlDriver`（`main_llm / decision_first`）以及操作与复核模式和授权；Mac 可改 `macUIMode`、`macUIProvider`、`macUIModel`、`macUIControls`、`macUIScreenshots`。通过 `runtime_status` 查看当前路由与降级原因（自动隐藏密钥）。

## 边界与源码索引

- iOS：`iosApp/iosApp/ModelDefaultsView.swift`、`iosApp/iosApp/Chat/Generation/ChatAuxiliaryGeneration.swift`、`iosApp/iosApp/IOSMagpieGatewayRouter.swift`、`IOSPhoneControlDriver.swift`、`IOSPhoneGoalLoop.swift`
- macOS：`macApp/AmberMac/Runtime/` 下 `DesktopSettings.swift`、`DesktopModelConfiguration.swift`、`DesktopMagpieGatewayRouter.swift`、`DesktopMacUIDecision.swift`、`DesktopMacUIFlow.swift`
- Android：`core/settings/src/main/kotlin/app/amber/core/settings/` 下 `PreferencesStore.kt`、`TaskModels.kt`，`ai/src/main/java/app/amber/ai/provider/magpie/MagpieGateway.kt`
- 鸿蒙：`harmony/chat/src/main/ets/chat/reasoning_levels.ts`、`harmony/entry/src/main/ets/di/ProviderModelRuntime.ets`
- 云端 amberd：`cloud-daemon/src/jvmMain/kotlin/app/amber/cloud/` 下 `config/CloudDaemonConfig.kt`、`runtime/CloudAgentKernel.kt`、`orchestration/OrchestrationModelAdapters.kt`
