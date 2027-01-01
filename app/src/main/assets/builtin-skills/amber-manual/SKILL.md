---
name: amber-manual
description: 回答 Amber 用法、设置、超时、限制、多端差异和故障问题前，先查本手册对应章节。
read-resources:
  - references/01-voice-and-tts.md
  - references/02-models-and-thinking.md
  - references/03-cloud-and-cross-device.md
  - references/04-proactive-and-tasks.md
  - references/05-chat-memory-context.md
  - references/06-permissions-and-control.md
  - references/07-plugins-skills-apps.md
  - references/08-settings-and-ui.md
  - references/09-troubleshooting.md
---

# Amber 使用手册

回答产品问题前必须读对应章节。先分清用户手里的设备、对话所在端和实际执行端。用户问另一端时按所问端回答。目标不清且答案有差异时，分端列明或询问端别。

用 `use_skill(name="amber-manual", path="references/01-voice-and-tts.md")` 查语音。其他主题替换为下表完整相对路径。一次读一章，跨主题依次查。

| 问题或关键词 | 章节 | path |
| --- | --- | --- |
| 没人说话多久挂断、陪聊续时、打断、伴读、语音条、外放隐私、iSH、音视频转写、在线优先、本机优先、仅本机、TinyASR | 01 语音与朗读 | `references/01-voice-and-tts.md` |
| 聊天和语音模型、识图、生图、思考档位、Magpie 换线、桌面操作决策、mac_ui_run、手机快速判断、操作主导、runtime_status | 02 模型与思考 | `references/02-models-and-thinking.md` |
| 扫码、本机与云端、派活与回传、iOS 跨端任务看板入口与红点、读网页、配图、看视频、音频、播客、`read_page`、`watch_video`、精读、`focus`、`source_ref`、B 站登录态、YouTube、跨端动态、跨端与来信、静默与来信、全部记录、去重、原文直达、默认静默交付、重试汇总、正文保留期、同步范围、锁屏交接、工具超时 | 03 多终端 | `references/03-cloud-and-cross-device.md` |
| 盯进展、定时提醒、心跳预算、专职 Bot、任务超时和停止、`data_manage`、主动消息收件箱 | 04 主动关注与任务 | `references/04-proactive-and-tasks.md` |
| Mac 外部来信、回车换行、多气泡、单行状态、历史、`memory_tool`、记忆归档、Wiki、上下文压缩 | 05 聊天与记忆 | `references/05-chat-memory-context.md` |
| 日常自动、完全托管、风控、批准、站点授权、仅本机内容、视觉权限、设备撤权、本机手机控制、操作主导、虚拟屏与看屏、桌面急停 | 06 权限与操控 | `references/06-permissions-and-control.md` |
| 插件触发与凭据槽、技能导入、MCP、Recipes、小应用更新与回滚、生成式 UI | 07 扩展与应用 | `references/07-plugins-skills-apps.md` |
| `app_config`、手机工作台、常用四行、多终端与连接、更多工具与主题配色、设置地图、发送快捷键、右上角计时和 Todo、右侧栏排序、折叠屏 | 08 设置与界面 | `references/08-settings-and-ui.md` |
| 换机、授权失效、没回执、无字幕、登录墙、阅读句柄失效、断话、没声音、后台中断、错误码 | 09 故障排查 | `references/09-troubleshooting.md` |

先答结论和操作，再给适用条件。区分出厂默认、已保存偏好和实际服务配置。说清从何时计时、到点发生什么、何时推迟。缺章、版本不符或未覆盖时说明未知，不照搬其他端参数。排障只收集必要的脱敏信息。文末源码路径相对各端仓库，iOS、macOS 与 amberd 共用 Apple 仓。

第 03 章协作源码见 iOS 的 IOSCollabCenter.swift、macOS 的 DesktopCollabCenter.swift、Android 的 CollabCenter.kt、鸿蒙的 collab_center.ts 及云端的 CollabCenterRoutes.kt 和 ReportDeliveryStore.kt。

第 03、06、09 章阅读功能的源码指引

- iOS 见 IOSPageReader.swift、IOSWebMountToolCatalog.swift、IOSWatchVideo.swift。与 macOS 共用 Chat/Media 下的 PageReading.swift、VideoReading.swift。
- macOS 见 DesktopPageReader.swift、DesktopSearchProviders.swift、DesktopVideoWatchService.swift。
- Android 见 WebMountReadPageTool.kt、ReadPage.kt、WatchVideo.kt。鸿蒙见 webmount/read_page.ts、watch_video.ts。
- amberd 见 DeviceToolMailbox.kt、DeviceToolRoutes.kt。

第 08 章设置源码（iOS、Mac、Android、鸿蒙、云端）依次为 SettingsHomeView.swift、DesktopSettingsView.swift、FoldableShellLayout.kt、SettingPage.ets、CrossDeviceTasks.kt。工作台见 iOS 的 AmberDuetWorkspaceDrawerSheet.swift、Android 的 PersonalAgentWorkspaceSheet.kt、鸿蒙的 ChatDrawer.ets。

第 02 章源码。手机操控见 IOSPhoneControlDriver.swift、IOSPhoneGoalLoop.swift，桌面见 DesktopMacUIDecision.swift、DesktopMacUIFlow.swift。

- iOS `iosApp/iosApp/ModelDefaultsView.swift`、`iosApp/iosApp/Chat/Generation/ChatAuxiliaryGeneration.swift`、`iosApp/iosApp/IOSMagpieGatewayRouter.swift`
- macOS `macApp/AmberMac/Runtime/` 下 DesktopSettings.swift、DesktopModelConfiguration.swift、DesktopMagpieGatewayRouter.swift
- Android `core/settings/src/main/kotlin/app/amber/core/settings/` 下 PreferencesStore.kt、TaskModels.kt，`ai/src/main/java/app/amber/ai/provider/magpie/MagpieGateway.kt`
- 鸿蒙 `harmony/chat/src/main/ets/chat/reasoning_levels.ts`、`harmony/entry/src/main/ets/di/ProviderModelRuntime.ets`
- amberd `cloud-daemon/src/jvmMain/kotlin/app/amber/cloud/` 下 config/CloudDaemonConfig.kt、runtime/CloudAgentKernel.kt、orchestration/OrchestrationModelAdapters.kt

第 06 章源码索引（iOS、Mac、Android、鸿蒙、云端）依次为 IOSPermissionModels.swift、DesktopAgentTasks.swift、PermissionDecisionResolver.kt、tool_permission.ts、CloudToolRegistry.kt。
