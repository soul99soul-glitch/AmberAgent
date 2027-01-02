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

回答产品问题前先读取对应章节。先分清用户当前所在设备、对话端和实际执行端；用户询问另一端时按所问端回答，目标不清且各端答案有差异时分端列明或先询问端别。

Mac 主聊和本机自主运行可通过 `autonomy_status` 只读查询上次结果、用量、下次计划、阻塞原因、授权与退避状态（不返回工作笔记正文或推理过程）。

使用 `use_skill(name="amber-manual", path="references/01-voice-and-tts.md")` 读取语音章节，其他主题替换为下表完整相对路径。建议按需一次读一章，跨主题再依次查询。

| 问题或关键词 | 章节 | path |
| --- | --- | --- |
| 没人说话多久挂断、陪聊续时、打断、近场拾音、主人声纹、伴读、语音条、外放隐私、iSH、音视频转写、在线优先、本机优先、仅本机、TinyASR | 01 语音与朗读 | `references/01-voice-and-tts.md` |
| 聊天和语音模型、识图、生图、改图、思考档位、Magpie 换线、自动化模型、桌面操作决策、mac_ui_run、手机快速判断、操作主导、runtime_status | 02 模型与思考 | `references/02-models-and-thinking.md` |
| 扫码、配对、本机与云端、派活与回传、iOS 跨端任务看板入口与红点、读网页、配图、看视频、音频、播客、`read_page`、`watch_video`、精读、`focus`、`source_ref`、B 站登录态、YouTube、跨端动态、跨端与来信、静默与来信、全部记录、去重、原文直达、默认静默交付、重试汇总、正文保留期、同步范围、锁屏交接、工具超时 | 03 多终端 | `references/03-cloud-and-cross-device.md` |
| Mac 自主运行、公开网页只读、自检、盯进展、持续工作条、拍板提醒、定时提醒、定时智能 UI 模板、心跳预算、专职 Bot、任务超时和停止、`data_manage`、主动消息收件箱 | 04 主动关注与任务 | `references/04-proactive-and-tasks.md` |
| Mac 外部来信、工作笔记、回车换行、多气泡、连发补充、单行状态、历史、`memory_tool`、常驻注入预算、记忆归档、Wiki、上下文压缩 | 05 聊天与记忆 | `references/05-chat-memory-context.md` |
| 日常自动、完全托管、风控、批准、站点授权、仅本机内容、视觉权限、设备撤权、本机手机控制、操作主导、虚拟屏与看屏、桌面急停 | 06 权限与操控 | `references/06-permissions-and-control.md` |
| 插件触发与凭据槽、技能导入、MCP、stdio MCP、Recipes、小应用更新与回滚、生成式 UI | 07 扩展与应用 | `references/07-plugins-skills-apps.md` |
| `app_config`、手机工作台、常用四行、多终端与连接、更多工具与主题配色、设置地图、Mac 多图气泡、发送快捷键、右上角计时和 Todo、右侧栏排序、折叠屏 | 08 设置与界面 | `references/08-settings-and-ui.md` |
| 换机、授权失效、没回执、无字幕、登录墙、阅读句柄失效、断话、没声音、后台中断、错误码 | 09 故障排查 | `references/09-troubleshooting.md` |

## 回答原则

先给出结论和操作步骤，再说明适用条件。区分出厂默认、已保存偏好和当前实际服务配置；涉及超时或提醒时，说清从何时起算、到点发生什么以及何时会推迟。若缺章、版本不符或手册未覆盖，应如实说明未知，不得照搬其他端参数。排障时仅收集必要的脱敏信息。各章末尾源码路径相对各自平台仓库，其中 iOS、macOS 与云端 amberd 共用 Apple 仓库。
