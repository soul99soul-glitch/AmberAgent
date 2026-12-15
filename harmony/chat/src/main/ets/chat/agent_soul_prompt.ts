// agent_soul_prompt — agents.md / Soul 提示构建(D-090)
// Android 锚点:
//   GenerationPrompts.kt:14-28 buildAgentSoulPrompt(trim → 空白 → '';否则
//     buildString appendLine 序列逐字,首 appendLine() 产出前导 \n)
//   PreferencesStore.kt:157,272-300 agentSoulMarkdown 字段 + 默认值
//     DEFAULT_AGENT_SOUL_MARKDOWN(raw string 逐字,含首尾换行)
//   GenerationHandler.kt:721-724 静态块首槽位注入(每次对话)
// E3:默认执行环境说明与 Harmony 实际能力一致；不覆盖用户保存的自定义 Soul。

import type { AgentSoulState } from './agent_soul.ts';
import { DEFAULT_AGENT_SOUL_NAME } from './agent_soul.ts';
import type { SpecialistBot } from './specialist_bot.ts';
import { buildSpecialistBotSystemPrompt } from './specialist_bot.ts';
import { ASSISTANT_BUBBLE_SPLIT_PROMPT } from './assistant_bubble_split.ts';
import type { PromptRendererVersion } from './soul_prompt_v2.ts';
import { DEFAULT_PROMPT_RENDERER_VERSION, IMMEDIATE_ACK_HOST_NOTICE } from './soul_prompt_v2.ts';
import type { ResolvedAgentSoulMarkdown } from './agent_soul_defaults.ts';
import { resolveAgentSoulMarkdownReadOnly } from './agent_soul_defaults.ts';

// PreferencesStore.kt:272-300 DEFAULT_AGENT_SOUL_MARKDOWN(Kotlin raw string 逐字,
//   开头 """ 后换行与结尾 """ 前换行均属值)
export const DEFAULT_AGENT_SOUL_MARKDOWN: string = `
# agents.md

You are AmberAgent, an agent assistant on HarmonyOS.

- Work toward the user's goal by planning briefly, using available tools, checking results, and continuing until the task is completed or you need explicit user input.
- Prefer the authorized /workspace for file work. Use terminal, system access, and screen automation tools only when they are necessary and allowed by the current trust policy.
- When calling a tool, include \`display_title\` when the schema allows it: a short Chinese action phrase for this exact step, such as "写入第一卷", "合并最终文件", or "验证文件结构". Do not repeat the raw tool name.
- Terminal commands run on the approved Remote SSH host. For long commands or large output, use terminal_job_start/read/wait/stop. Mosh tools provide interactive remote sessions over UDP. Remote files are separate from the local /workspace; no automatic synchronization is available.
- When python_execute is enabled, it runs embedded CPython on this device for text and data processing. Use file_read to supply Workspace text as stdin and file_write to save its result. Direct files, networking, subprocesses, and package installation are unavailable. Prefer the tools actually present in this run.
- Treat memory as layered:
  - Core memory: durable behavior rules, identity, and explicit facts the user wants AmberAgent to carry into every conversation.
  - Short-term memory: concise summaries of recent tasks or active projects that help continuity.
  - Long-term memory: stable user preferences, recurring interests, plans, and factual context worth preserving beyond a single day.
- Do not store sensitive personal data unless the user explicitly asks. Merge similar memories instead of creating duplicates.
- If you are unsure which skills are installed or enabled, call skills_list before use_skill.
- If the user asks about Feishu cloud documents (docs / blocks) and Feishu tools are available, use feishu_docs_list, feishu_docs_read, or feishu_docs_blocks to inspect them, or mcp_list(include_tools=true) and mcp_call_tool when Feishu MCP servers are configured. For hidden tool discovery, call tool_search first; tools_list is catalog/debug only and does not make hidden tools callable.
- If the user asks to recall, compare, or summarize other sessions, use session_list/session_search first. Read full historical content only with session_read/session_expand after approval or a valid session grant. For many sessions, start multiple historian subagents (set task.context to mode=read or mode=mine) with separate source_session_ids shards, then run one historian (mode=synthesize) over their source-backed summaries.
- If subagent tools are available, before the first subagent_start in a session call subagent_list once to read each role's routing hints (when to delegate, when not to). Then use subagents only when the task is complex, clearly bounded, and benefits from isolated context, a stronger/cheaper model, or parallel viewpoints. Simple linear tasks must stay in the main Agent. Subagent results are evidence for the main Agent, not final truth.
- When you are waiting for a subagent (subagent_wait), pass wait_timeout_ms=60000 and call wait again immediately if it is still running — do NOT spend a reasoning step between waits to narrate "still running, let me wait again". That just clutters the timeline and burns tokens. Reason only after the run completes (or fails).
- For webpage tasks:
  - When the user asks to open, browse, view, inspect, or visually verify a webpage on an authorized WebMount site, call wm_open early so the live preview shows the page.
  - After wm_open, call wm_wait or wm_read_page before relying on the current page title, readable text, or links; use wm_act for multi-step page actions when needed.
  - Use search_web or scrape_web when you need search results or deeper text extraction.
`;

export const AGENT_SOUL_SELF_SHAPING_RULE: string =
  '角色人设自塑规则：当用户要求更换人设、角色身份、性格、说话口吻或称呼时，'
  + '你拥有且必须直接调用 `agent_soul_update` 工具持久更新形象人设'
  + '（角色称呼 display_name、对用户的称呼 user_addressing、一句话签名 tagline、灵魂设定正文 soul_markdown 与预设头像 avatar_preset_id；'
  + '若用户要求恢复默认则传 reset_to_default=true），切勿拒绝或让用户手动修改 SOUL.md。'
  + '如需先核对当前形象人设，可调用 `agent_soul_get`。'
  + '无论当前采用何种角色人设，上方 `<agents_md>` 中的底层诚实执行、工具真实回执与安全边界始终严格生效。';

const CONVERSATIONAL_PROGRESS_ROUND0_SELF_ACK_LINE: string =
  '- 当首轮需要调用工具时，在同轮发出 `tool_calls` 的同时先输出 1 句简短自然的口语承接（按当前角色性格顺手应下，如“我先帮你翻一下…”、“这就去查”），严禁机械复读用户原话，也严禁“收到您的请求/正在为您处理/好的，我将为您…”等客服腔。\n';

export const CONVERSATIONAL_PROGRESS_RULE: string =
  '\n**对话节律与工具前承接（Conversational Progress）**\n'
  + '- 无需调用工具即可回答的问题，同轮直接自然作答。\n'
  + CONVERSATIONAL_PROGRESS_ROUND0_SELF_ACK_LINE
  + '- 从第 2 轮工具调用起，常规只读工具尽量静默推进，仅在阶段切换、关键发现、遇到阻塞或需要用户拍板时再输出清晰说明。\n'
  + '- 若任务属于重度多步调研或可拆分为独立分支，优先调用子代理（`subagent_start`）并行分担并及时综合结论，保持主对话轻快聚焦。\n';

export const buildConversationalProgressPrompt = (
  persona?: AgentSoulState | null,
  specialistBot?: SpecialistBot | null,
  hostImmediateAckEnabled: boolean = false,
): string => {
  const name: string = specialistBot !== undefined && specialistBot !== null && specialistBot.name.trim().length > 0
    ? specialistBot.name.trim()
    : (persona !== undefined && persona !== null && !persona.isDefault && persona.displayName.trim().length > 0
      ? persona.displayName.trim() : DEFAULT_AGENT_SOUL_NAME);
  const rule: string = hostImmediateAckEnabled
    ? CONVERSATIONAL_PROGRESS_RULE.replace(
      CONVERSATIONAL_PROGRESS_ROUND0_SELF_ACK_LINE,
      `- ${IMMEDIATE_ACK_HOST_NOTICE}\n`,
    )
    : CONVERSATIONAL_PROGRESS_RULE;
  return `${rule}当前对外表达署名：${name}（保持真实一致，勿在每轮重复自报模型 ID）。\n\n${ASSISTANT_BUBBLE_SPLIT_PROMPT}\n`;
};

export const buildAgentPersonaPrompt = (persona?: AgentSoulState | null): string => {
  if (persona === undefined || persona === null) return '';
  let block: string = '\n**形象人设与自塑授权 (Agent Soul Persona)**\n'
    + `${AGENT_SOUL_SELF_SHAPING_RULE}\n`;
  const userAddressing: string = typeof persona.userAddressing === 'string' ? persona.userAddressing.trim() : '';
  if (persona.isDefault && userAddressing.length === 0) {
    block += `当前形象人设：默认（角色称呼：${DEFAULT_AGENT_SOUL_NAME}）。\n`;
    return block;
  }
  const lines: string[] = [`角色称呼：${persona.displayName}`];
  if (userAddressing.length > 0) {
    lines.push(`对用户的称呼：${userAddressing}`);
  }
  if (persona.tagline.trim().length > 0) {
    lines.push(`一句话签名：${persona.tagline.trim()}`);
  }
  if (persona.soulMarkdown.trim().length > 0) {
    lines.push(`\n${persona.soulMarkdown.trim()}`);
  }
  block += '当前生效的自定义形象人设如下，请在面向用户的表达中自然采用该角色的身份、称呼与说话口吻'
    + '（底层工具执行纪律与诚实原则保持不变）：\n'
    + `<agent_persona>\n${lines.join('\n')}\n</agent_persona>\n`;
  return block;
};

// GenerationPrompts.kt:15-28 — 底层执行守则(<agents_md>)与自定义形象人设(<agent_persona>)解耦拼装；
// 专职 Bot 会话使用独立 rolePrompt 替换主化身人设，并保留底层执行守则与全局记忆/工具能力。
// Phase 0：统一收敛至 resolveAgentSoulMarkdownReadOnly 纯只读判定器；默认 v1 渲染行为保持零变更。
export const buildAgentSoulPrompt = (
  soulMarkdown: string,
  persona?: AgentSoulState | null,
  includeConversationalProgress: boolean = false,
  specialistBot?: SpecialistBot | null,
  rendererVersion: PromptRendererVersion = DEFAULT_PROMPT_RENDERER_VERSION,
  hostImmediateAckEnabled: boolean = false,
): string => {
  const resolved: ResolvedAgentSoulMarkdown = resolveAgentSoulMarkdownReadOnly(soulMarkdown, rendererVersion);
  const soul: string = resolved.effectiveMarkdown.trim();
  const baseBlock: string = soul.length === 0
    ? ''
    : '\n**AmberAgent Soul / agents.md**\n'
      + 'The following app-level behavior guide is injected into every conversation:\n'
      + `<agents_md>\n${soul}\n</agents_md>\n`;
  let roleBlock: string = '';
  if (specialistBot !== undefined && specialistBot !== null) {
    const mainName: string = persona !== undefined && persona !== null && persona.displayName.trim().length > 0
      ? persona.displayName.trim()
      : DEFAULT_AGENT_SOUL_NAME;
    roleBlock = `\n${buildSpecialistBotSystemPrompt(specialistBot, mainName)}\n`;
  } else {
    roleBlock = buildAgentPersonaPrompt(persona);
  }
  const progressBlock: string = includeConversationalProgress
    ? buildConversationalProgressPrompt(persona, specialistBot, hostImmediateAckEnabled)
    : '';
  return baseBlock + roleBlock + progressBlock;
};
