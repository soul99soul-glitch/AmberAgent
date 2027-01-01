# 02 默认模型与思考等级

手机「默认模型」，服务商下轮生效。语音跟聊天，极速见01。

Mac「服务商与模型」改类型（⌘S）。按ID推断，默认聊天。「默认模型→辅助模型→图片生成」仅列已启用生图。其余仅聊天。

- iOS 语音失效回聊天。Mac 辅助项失效按所选服务商解析，未单选视觉模型隐藏等级。
- Android 按 ID 查，通话优先可用聊天类语音模型，否则回聊天。标题、建议、压缩优先指定可用项。
- 鸿蒙依次选助手、全局、首个认证可用聊天模型，精确指定另算。主动陪伴跟聊天，语音、标题、建议、压缩可回聊天。
- amberd 按快照路由，配对端查配置。Worker 先偏好后默认，移除报错。默认 claude/claude-sonnet-4-5-20250929，L2 深查用 deepseek/deepseek-chat，Gemini 决策默认关。以部署为准。

自动化默认跟聊天，可单设思考。iOS「辅助任务」管手机、网页，Mac管桌面。操作、观察或重规划可发对话和画面给服务商。失效、媒体不兼容、超窗、iOS 工具预算耗尽回聊天。首轮、新消息、深度纠偏、总结用聊天。快速判断独立。

## 思考等级

未知聊天模型默认支持工具和思考，手动优先。iOS、Mac 关工具后自动化列表隐藏该项。

- Kimi `k3.2-flash` 支持 1M、图片和视频，仅 low/high/max，默认 high。
- Gemini 4 Neon/Hydrogen 最高 xhigh，Carbon/Argon 最高 high。GPT-6.1 Terra 可关，6.2 Astra/Sol、6.3 Astra 最低 low。
- Claude 5.5/5.6、Fable 5.2、MiniMax M4、Step-5 最高 max。GLM-5.4 选 low/high/max，Qwen4-Max 可关或选 low/high/xhigh。

自动档先组设置再模型默认。Android可按ID记忆。Android、鸿蒙DeepSeek可关或选高、最高。思考卡仅管显示，Mac默认折叠旧记录、开自动展开。

Apple、Android压缩和视觉默认关，辅助档不支持取最低。iOS保留偏好，快速应答可关或取最低。

鸿蒙仅语音、压缩、OCR 显示档位。语音跟随，失效取最低，后两者默认最低。标题、建议关思考，记忆提取默认自动，可跟压缩再回聊天。Daydream 默认跟压缩，可改跟记忆提取。

## 对话生图与改图

Mac本机主助手需开工具和生图插件。

- `generate_image` v2 传 `prompt`，`count` 1–4 张，默认 1。可选 `aspect_ratio`（如 16:9）、`resolution`（1K/2K/4K）。`model` 用启用的生图 ID，仅本次。
- `reference_images` 数组逐图标注，如 Apple 端 `{"source":"attached:1","label":"人物"}`。`attached:N` 从 1 起，Android、鸿蒙逐张用图片 URI。勿贴 base64。
- `all_attached` 取本条全部附图（Android、鸿蒙取最近含图消息），`latest_generated` 续改上批末张。Apple 用 `files[].url` 指定某张，`latest` 指用户图。`persona` 用角色图，iOS、Android 须启用，鸿蒙用静态头像，Mac 请附图。
- Google 原生 Nano Banana 3/2.1 支持改图，最多 14 张参考图。百炼 `qwen-image-3.5` 最多 10 张，本地每张≤10 MB。旧域名被拦，改用 01 专属地址。4K 降至 2K，见回执 `actual_resolution`。
- 四端视觉主模型近两轮用户图共≤4张预览，长边≤1024px，原始JPEG每张≤512 KiB。Android三档压缩仍超限跳过。鸿蒙通话或密集看屏仅取本轮最近生图。预览随请求发，不存会话库。文本模型收回执和引用，鸿蒙可附描述，勿声称看过。

## 识图与线路

主模型无视觉时，iOS视觉模型转文字，Android开看图模型，鸿蒙配OCR。

- Magpie 局域网主备各探测 600ms，公网隧道 2.5 秒，失败冷却 30 秒，不限生成时长。iOS、Android 纯蜂窝仅公网。鸿蒙无专用双路。Apple 遇 400/401/403/429 查参数、认证或额度。
- Android「设置→服务商→Magpie」至少填一个地址，非回环需认证，公网 HTTPS，统一 /v1。成功优先 30 秒，全冷却仍可试，刷新列表重测。仅正文前遇 502/503/504 等可换线，禁重放、常规重试和转视觉重试。

## 快速判断

iOS「运行环境→快速判断模型」、Mac「服务商与模型→桌面操作决策」选百炼（decision-model，≤16题、1张授权截图）或 Gemini（默认 gemini-decision-2，可选1）。密钥分存，空地址用默认，百炼可复用语音空间。iOS Gemini 400 用「测试连接」核对ID。

### iPhone 操作主导

「本机手机控制→操作主导」默认主 LLM。决策主导需模型、密钥、phoneActions、任务和界面文字授权。缺项、认证暂停或冷却回主 LLM，保留偏好。配对、喊停见06。

- phone_run_goal 可在已授权打开的App内跨页，默认20步，限30步、180秒。主 LLM 看屏结合下一步和阻碍核实 goal_reached。独立复核需 phoneVerification。text_slots 限4项非敏感文字，输入即移除。停滞、缺输入或遇阻交回。
- subgoals 给1–30个有序单动作，与 steps/actions 互斥。未知动作写 completion。条件已满足须目标变化，否则留进度交回。完整界面可本地点唯一低风险按钮。forbidden_labels 限32项含子标题，forbidden_actions 可禁 tap（含弹窗）、type、swipe。提交交主模型。
- 安全获权时稀疏或重名页可附896px编号图，稠密页按需补一次。新版 Runner 用 /amber/act 操作并取界面，旧版分步。

### Mac 桌面

「连接与权限→权限」开辅助功能，截图加屏幕录制，急停缺权开输入监控。普通聊天须授权并开工具。

- mac_ui_snapshot 读前窗，Amber在前取下层，可退主屏。无控件按权限截图，image=false禁用。画面、控件可发模型，自绘或含敏感内容。
- mac_ui_act 除启动须最新snapshot_id。聚焦可切窗，其他可核对bundle_id、window_id（字符串或正整数）。启动≤3.5秒绑最前普通窗，跨进程须唯一实例，焦点根稳定120ms。支持快捷键、非安全框覆写、菜单、只读等待。等静默120ms，最多1.5秒。
- 漏读可报traversal_incomplete=true、mask_coverage=partial，禁截图。redacted需遮敏，blocked无法安全供图。控件可附非敏感静态值如value="42"。
- 单步status=dispatched后verification=verified指同窗同名控件值变化，仍须核对目标。unverified不代表失败或遮敏，先观察勿重放。
- mac_ui_run限20步、180秒。本机可按ID切回，切窗重绑。默认off不发任务、控件或遮罩图。shadow只请求不用答案。远端、off、shadow或缺密钥须给1–12步，可回原画面。本机active获准发控件可直接或接续决策。
- 同窗同阶段同策略同因失败两次换策略，第三次、重用耗尽策略或累计四次无进展即停。纯参数错不计，保留快照查field和failed_predicate。新弹窗或派发未核实交回勿重放。撤权、取消或安全输入即停。

本机完全托管且关风控自动执行已授权动作及明确要求的提交。谨慎或远端L3须批。密码、系统授权本人处理。执行或等启动时Esc或150ms内移鼠≥48点急停，已发不可撤，结果不明先核对。

手机mac_run_task须Mac授权远程任务和屏幕画面，看屏不含操作。高风险批准需独立设备前台生物验证，旧端缺证明到Mac处理。

### 助手自控

app_config 用 models.automation，iOS reasoning.automation，Mac automationThinking。jev.apiStyle选服务商，jev.endpoint改址。settings 下 iOS phoneControlDriver（main_llm/decision_first），分设操作和复核模式与授权。Mac macUIMode、macUIProvider、macUIModel、macUIControls、macUIScreenshots。runtime_status查路由及降级原因，隐藏密钥。
