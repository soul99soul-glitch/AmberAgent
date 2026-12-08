// subagent_pixel_persona — 422 内容风控友好文案、24 位 DQ 像素角色命名与独立 RPG 人设、
// 活人白话活动状态与归队叠放胶囊纯逻辑（对齐 iOS fd474a3e..6f9e7fed）

import { ProviderResponseError } from './provider_response_error.ts';

export type DqPixelMotionPattern = 'hop' | 'breathe' | 'float';

export interface SubAgentResolvedPixelIdentity {
  displayName: string;
  avatarIdentity: string;
  debugIdentifier: string | null;
}

export interface SubAgentPixelIdentityInput {
  nickname?: string | null;
  roleName?: string | null;
  rawIdentifier?: string | null;
  fallbackIdentity: string;
}

export interface SubAgentReturnBatchItem {
  id: string;
  displayName: string;
  avatarIdentity: string;
}

export const CONTENT_SAFETY_FRIENDLY_MESSAGE: string =
  '上游模型触发了内容安全拦截，可换个说法或切换模型重试。';

// 与 SubAgentAvatar.ets 的 24 个 16×16 像素画顺序严格一一对应（索引 0..23）。
export const DQ_PIXEL_SPRITE_NAMES: string[] = [
  '勇者', '魔王', '鸟人', '猪头人', '巫师', '骑士',
  '骷髅', '史莱姆', '蘑菇怪', '外星人', '龙', '猫妖',
  '狐狸', '南瓜怪', '独眼巨人', '机器人', '树精', '幽灵',
  '石头人', '章鱼', '精灵', '忍者', '天使', '蝙蝠',
];

const DQ_PIXEL_MOTION_PATTERNS: DqPixelMotionPattern[] = [
  'hop', 'breathe', 'hop', 'breathe', 'float', 'breathe',
  'hop', 'breathe', 'breathe', 'float', 'breathe', 'hop',
  'hop', 'breathe', 'breathe', 'float', 'breathe', 'float',
  'breathe', 'float', 'hop', 'hop', 'float', 'float',
];

const DQ_PIXEL_FALLBACK_FLAVOR: string =
  '干练务实、条理清晰，专注按指令核查并简洁交付结果。';

const DQ_PIXEL_FLAVORS: string[] = [
  '热血爽朗、直击重点，带着冒险小队领队的利落干劲汇报进展。',
  '略带傲娇霸气但严守指令，言辞干脆笃定，重效率与硬核结论。',
  '轻盈敏锐、视野开阔，擅长居高临下快速梳理全局脉络。',
  '实在坦率、皮实肯干，不绕弯子，把干货和坑位实打实摊开。',
  '沉稳条理、思虑缜密，善用清晰结构归纳因果与关键依据。',
  '忠恳严谨、守诺可靠，重核实与边界，汇报条分缕析。',
  '带一点克制冷幽默、干练精简，去冗留精，直给核心事实。',
  '软萌勤快、灵活百搭，语气轻快友善但不失条理与准确。',
  '细心耐性、慢工出细活，擅长在细节角落里挖出容易遗漏的线索。',
  '好奇客观、视角新奇，习惯用冷静理性的外部观察提炼规律。',
  '沉厚威严、格局稳健，语气从容有分量，直指本质与关键取舍。',
  '机灵敏锐、灵巧跳脱，嗅觉准、出手快，三言两语点中要害。',
  '聪慧机变、洞察细腻，善于发现隐藏关联并给出巧思建议。',
  '俏皮明快、活力清爽，汇报生动清晰、不拖泥带水。',
  '专注盯紧单一目标、实诚有力，认准要点一查到底。',
  '冷静精准、零废话，按数据与事实结构化输出执行结果。',
  '温和稳重、耐心周全，条理柔和舒缓，照顾上下文连贯性。',
  '轻快悄然、神出鬼没但办事靠谱，摸清情报后利落回传。',
  '憨厚扎实、稳如磐石，一步一印核对事实，结论经得起检验。',
  '多线并进、手脚利落，善于同时理顺多头信息并规整汇总。',
  '清雅细致、审慎敏锐，注重措辞清透与细节准确性。',
  '极简直给、隐秘迅捷，省去多余铺垫，直呈关键发现与结论。',
  '温和细致、体贴清晰，表达有序安稳，把复杂情况讲得明白。',
  '敏锐果断如夜间雷达，擅长在繁杂信息中迅速捕捉关键信号。',
];

const KNOWN_IDENTITY_PREFIXES: string[] = ['dq:', 'dynamic:', 'role:', 'reference:', 'call:'];

const GENERIC_DISPLAY_NAMES: Set<string> = new Set<string>([
  '子代理', '主代理', '助手', '帮手', '小帮手', '代理', '任务',
  'subagent', 'agent', 'assistant', 'worker', 'helper',
]);

// 按名称长度降序排列，避免短名（如「龙」）截胡长名。
interface IndexedSpriteName {
  name: string;
  index: number;
}

const NAMES_BY_LENGTH_DESC: IndexedSpriteName[] = DQ_PIXEL_SPRITE_NAMES
  .map((name: string, index: number): IndexedSpriteName => ({ name, index }))
  .sort((a: IndexedSpriteName, b: IndexedSpriteName): number => b.name.length - a.name.length);

// ===== 1. 422 内容风控识别与友好错误文案 =====

/**
 * 提取传输层 HTTP 状态码（4xx/5xx），避免把上游 JSON 正文里的普通数字误判为 HTTP 状态。
 */
export const extractProviderHttpStatus = (message: string): number | null => {
  const lower: string = message.trim().toLowerCase();
  const match: RegExpMatchArray | null = lower.match(
    /(?:^|\bhttp\s+|\b(?:request failed|failed to get response|invalid):\s*|\bstatus(?: code)?(?:\s*:\s*|\s+))([45][0-9]{2})(?:\b|$)/,
  );
  if (match === null || match.length < 2) return null;
  const parsed: number = Number(match[1]);
  return Number.isInteger(parsed) ? parsed : null;
};

export const providerErrorHttpStatus = (error: unknown): number | null => {
  if (error instanceof ProviderResponseError && error.httpStatus !== null) return error.httpStatus;
  return extractProviderHttpStatus(error instanceof Error ? error.message : String(error));
};

const containsStandaloneNumericToken = (token: string, text: string): boolean => {
  let start: number = 0;
  while (start < text.length) {
    const idx: number = text.indexOf(token, start);
    if (idx < 0) return false;
    const prevOk: boolean = idx === 0 || !/[0-9]/.test(text.charAt(idx - 1));
    const afterIdx: number = idx + token.length;
    const afterOk: boolean = afterIdx >= text.length || !/[0-9]/.test(text.charAt(afterIdx));
    if (prevOk && afterOk) return true;
    start = afterIdx;
  }
  return false;
};

/**
 * 识别上游 422 / new_sensitive / 1027 等内容风控拦截。
 * 传输层状态明确时只将 422 识别为内容拦截。
 */
export const isContentSafetyRejection = (rawMessage: string): boolean => {
  const trimmed: string = rawMessage.trim();
  if (trimmed.length === 0) return false;
  const lower: string = trimmed.toLowerCase();
  const status: number | null = extractProviderHttpStatus(lower);
  if (status !== null) return status === 422;
  if (lower.includes('nsurlerrordomain')) return false;

  if (
    lower.includes('new_sensitive') ||
    lower === '1027' ||
    lower.includes('(1027)') ||
    lower.includes('content_filter') ||
    /"(?:code|type)"\s*:\s*"(?:content_policy|content_policy_violation)"/.test(lower) ||
    lower.includes('blocked by content') ||
    lower.includes('sensitive_content') ||
    lower.includes('data_inspection_failed') ||
    lower.includes('moderation_blocked') ||
    lower.includes('content moderation') ||
    lower.includes('inappropriate content') ||
    lower.includes('内容安全') ||
    lower.includes('敏感内容')
  ) {
    return true;
  }

  if (
    containsStandaloneNumericToken('1027', lower) &&
    (lower.includes('sensitive') || lower.includes('422') || lower.includes('output') || lower.includes('error') || lower.includes('code'))
  ) {
    return true;
  }

  if (
    lower.includes('unprocessable_entity_error') &&
    (lower.includes('sensitive') || lower.includes('safety') || lower.includes('content filter') || lower.includes('content policy'))
  ) {
    return true;
  }

  if (
    lower.includes('safety') &&
    (lower.includes('block') || lower.includes('filter') || lower.includes('violat') ||
      lower.includes('reject') || lower.includes('prohibited') || lower.includes('intercept') || lower.includes('422'))
  ) {
    return true;
  }

  return false;
};

/**
 * 将上游原始错误转为适合聊天界面展示的友好文案（422 内容风控优先提示，保留其他错误原样）。
 */
export const formatFriendlyProviderError = (rawMessage: string, httpStatus: number | null = null): string => {
  const trimmed: string = rawMessage.trim();
  if (httpStatus === 422 || (httpStatus === null && isContentSafetyRejection(trimmed))) {
    return CONTENT_SAFETY_FRIENDLY_MESSAGE;
  }
  return trimmed;
};

// ===== 2. DQ 24 位像素角色随机命名、昵称一致性与独立 RPG 人设 =====

const normalizedSpriteNameToken = (raw: string): string => {
  let token: string = raw.trim();
  const lower: string = token.toLowerCase();
  for (const prefix of KNOWN_IDENTITY_PREFIXES) {
    if (lower.startsWith(prefix)) {
      token = token.substring(prefix.length);
      break;
    }
  }
  const slashIdx: number = Math.max(token.lastIndexOf('/'), token.lastIndexOf('\\'));
  if (slashIdx >= 0) token = token.substring(slashIdx + 1);
  token = token.trim();
  while (token.startsWith('@')) token = token.substring(1).trim();
  while (token.endsWith('@')) token = token.substring(0, token.length - 1).trim();
  return token;
};

const stableSpriteHash = (identity: string): number => {
  let hash: number = 2166136261;
  for (let i: number = 0; i < identity.length; i++) {
    hash ^= identity.charCodeAt(i);
    hash = Math.imul(hash, 16777619) >>> 0;
  }
  return hash >>> 0;
};

export const dqSpriteIndexForName = (name: string): number | null => {
  const token: string = normalizedSpriteNameToken(name);
  if (token.length === 0) return null;
  const idx: number = DQ_PIXEL_SPRITE_NAMES.indexOf(token);
  return idx >= 0 ? idx : null;
};

export const dqSpriteIndexForIdentity = (identity: string): number => {
  const exact: number | null = dqSpriteIndexForName(identity);
  if (exact !== null) return exact;
  const trimmed: string = identity.trim();
  if (trimmed.toLowerCase().startsWith('dq:')) {
    const body: string = trimmed.substring(3);
    const parts: string[] = body.split(/[|:/]/);
    const head: string = parts.length > 0 ? parts[0].trim() : body.trim();
    const headIdx: number = DQ_PIXEL_SPRITE_NAMES.indexOf(head);
    if (headIdx >= 0) return headIdx;
  }
  for (const entry of NAMES_BY_LENGTH_DESC) {
    if (trimmed.includes(entry.name)) return entry.index;
  }
  return stableSpriteHash(trimmed.length > 0 ? trimmed : 'subagent') % DQ_PIXEL_SPRITE_NAMES.length;
};

export const dqSpriteNameForIdentity = (identity: string): string =>
  DQ_PIXEL_SPRITE_NAMES[dqSpriteIndexForIdentity(identity)];

export const dqSpriteMotionPattern = (spriteIndex: number): DqPixelMotionPattern => {
  const safe: number = ((spriteIndex % DQ_PIXEL_MOTION_PATTERNS.length) + DQ_PIXEL_MOTION_PATTERNS.length) % DQ_PIXEL_MOTION_PATTERNS.length;
  return DQ_PIXEL_MOTION_PATTERNS[safe];
};

/**
 * 清理自动生成的 `_2` / `-3` / ` 2` / `#4` 尾部数字，仅用于展示层回退名，不改内部寻址。
 */
export const cleanSubAgentFallbackDisplayName = (raw: string): string => {
  const trimmed: string = raw.trim();
  const slashIdx: number = Math.max(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'));
  let working: string = slashIdx >= 0 ? trimmed.substring(slashIdx + 1) : trimmed;
  working = working.trim();
  while (working.startsWith('@')) working = working.substring(1).trim();
  while (working.endsWith('@')) working = working.substring(0, working.length - 1).trim();
  if (working.length === 0) return '';
  let changed: boolean = true;
  while (changed) {
    changed = false;
    const match: RegExpMatchArray | null = working.match(/(?:[_\-\s#]+)\d+$/);
    if (match !== null && match.index !== undefined) {
      const candidate: string = working.substring(0, match.index).trim();
      if (candidate.length > 0) {
        working = candidate;
        changed = true;
      }
    }
  }
  return working;
};

export const isMeaningfulChineseSubAgentName = (candidate: string): boolean => {
  const trimmed: string = candidate.trim();
  if (trimmed.length === 0) return false;
  if (GENERIC_DISPLAY_NAMES.has(trimmed.toLowerCase())) return false;
  for (let i: number = 0; i < trimmed.length; i++) {
    const code: number = trimmed.charCodeAt(i);
    if ((code >= 0x4e00 && code <= 0x9fff) || (code >= 0x3400 && code <= 0x4dbf) || (code >= 0xf900 && code <= 0xfaff)) {
      return true;
    }
  }
  return false;
};

const extractPathTail = (raw: string | null | undefined): string | null => {
  if (raw === null || raw === undefined) return null;
  const trimmed: string = raw.trim();
  if (trimmed.length === 0) return null;
  const slashIdx: number = Math.max(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'));
  let tail: string = slashIdx >= 0 ? trimmed.substring(slashIdx + 1).trim() : trimmed;
  while (tail.startsWith('@')) tail = tail.substring(1).trim();
  while (tail.endsWith('@')) tail = tail.substring(0, tail.length - 1).trim();
  return tail.length > 0 ? tail : null;
};

const diagnosticId = (rawToken: string | null, displayName: string): string | null => {
  if (rawToken === null || rawToken.length === 0) return null;
  if (rawToken === displayName || GENERIC_DISPLAY_NAMES.has(rawToken.toLowerCase())) return null;
  return rawToken;
};

/**
 * 全表面统一的像素子代理昵称与形象解析（派发卡 / 活动条 / 归队卡 / 详情抽屉共用）：
 * 1) 显式 DQ 中文像素角色名 → 名字与 16×16 形象 100% 一致；
 * 2) 显式有意义的中文角色名 → 保留中文名并匹配稳定形象；
 * 3) 英文/slug 标识（如 explorer_2 / research_3）或通用/空名 → 映射到对应 DQ 中文名，原始标识降级为 debugIdentifier。
 */
export const resolveSubAgentPixelIdentity = (
  input: SubAgentPixelIdentityInput,
): SubAgentResolvedPixelIdentity => {
  const trimmedFallback: string = input.fallbackIdentity.trim();
  const rawToken: string | null =
    extractPathTail(input.rawIdentifier) ??
    extractPathTail(input.roleName) ??
    extractPathTail(input.nickname);

  const candidates: Array<string | null | undefined> = [
    input.nickname,
    input.roleName,
    input.rawIdentifier,
  ];
  for (const cand of candidates) {
    if (cand === null || cand === undefined) continue;
    const idx: number | null = dqSpriteIndexForName(cleanSubAgentFallbackDisplayName(cand));
    if (idx === null) continue;
    const dqName: string = DQ_PIXEL_SPRITE_NAMES[idx];
    let alignedIdentity: string;
    if (trimmedFallback.length > 0 && dqSpriteIndexForIdentity(trimmedFallback) === idx) {
      alignedIdentity = trimmedFallback;
    } else if (trimmedFallback.length > 0) {
      alignedIdentity = `dq:${dqName}|${trimmedFallback}`;
    } else {
      alignedIdentity = `dq:${dqName}`;
    }
    return {
      displayName: dqName,
      avatarIdentity: alignedIdentity,
      debugIdentifier: diagnosticId(rawToken, dqName),
    };
  }

  const chineseCandidates: Array<string | null | undefined> = [input.nickname, input.roleName];
  for (const cand of chineseCandidates) {
    if (cand === null || cand === undefined) continue;
    const cleaned: string = cleanSubAgentFallbackDisplayName(cand);
    if (isMeaningfulChineseSubAgentName(cleaned)) {
      const effectiveIdentity: string = trimmedFallback.length > 0 ? trimmedFallback : `dynamic:${cleaned}`;
      return {
        displayName: cleaned,
        avatarIdentity: effectiveIdentity,
        debugIdentifier: diagnosticId(rawToken, cleaned),
      };
    }
  }

  let effectiveIdentity: string;
  if (trimmedFallback.length > 0) {
    effectiveIdentity = trimmedFallback;
  } else if (rawToken !== null && rawToken.length > 0) {
    effectiveIdentity = `dynamic:${rawToken.toLowerCase()}`;
  } else {
    effectiveIdentity = 'dynamic:subagent';
  }
  const dqName: string = dqSpriteNameForIdentity(effectiveIdentity);
  return {
    displayName: dqName,
    avatarIdentity: effectiveIdentity,
    debugIdentifier: diagnosticId(rawToken, dqName),
  };
};

/**
 * 从 24 位 DQ 像素角色中随机抽取，不绑死职责；同父会话内优先去重。
 */
export const pickRandomDqNickname = (
  excluding: Set<string> = new Set<string>(),
  randomUnit: () => number = Math.random,
): string => {
  const excluded: Set<string> = new Set<string>();
  excluding.forEach((raw: string): void => {
    const t: string = raw.trim();
    if (t.length > 0) excluded.add(t);
  });
  let pool: string[] = DQ_PIXEL_SPRITE_NAMES.filter((name: string): boolean => !excluded.has(name));
  if (pool.length === 0) pool = DQ_PIXEL_SPRITE_NAMES;
  const r: number = randomUnit();
  const unit: number = Number.isFinite(r) ? Math.min(0.999999, Math.max(0, r)) : 0;
  const idx: number = Math.floor(unit * pool.length);
  return pool[idx];
};

export const subAgentPixelPersonaFlavor = (nickname: string | null | undefined): string => {
  if (nickname === null || nickname === undefined) return DQ_PIXEL_FALLBACK_FLAVOR;
  const idx: number | null = dqSpriteIndexForName(nickname);
  if (idx === null) return DQ_PIXEL_FALLBACK_FLAVOR;
  return DQ_PIXEL_FLAVORS[idx] ?? DQ_PIXEL_FALLBACK_FLAVOR;
};

/**
 * 为像素子代理构建独立轻 RPG 人设与主从统领层级提示词，彻底隔离主代理亲密 AgentSoul。
 */
export const buildSubAgentPixelPersonaPrompt = (
  nickname: string | null | undefined,
  mainAgentName: string | null | undefined = null,
): string => {
  const trimmedNick: string = nickname !== null && nickname !== undefined ? nickname.trim() : '';
  const resolvedNick: string = trimmedNick.length > 0 ? trimmedNick : '像素帮手';
  const trimmedMain: string = mainAgentName !== null && mainAgentName !== undefined ? mainAgentName.trim() : '';
  const commanderLabel: string = trimmedMain.length > 0 ? `主代理「${trimmedMain}」` : '主代理';
  const flavorText: string = subAgentPixelPersonaFlavor(resolvedNick);
  return (
    '【像素小分队独立身份与统领层级】\n' +
    `- 你是像素小分队成员「${resolvedNick}」，受用户与${commanderLabel}共同统领调遣。\n` +
    `- 专属风格：${flavorText}\n` +
    `- 边界要求：只用自身形象的简练风格完成任务并向用户和${commanderLabel}汇报，绝不继承或模仿主代理的亲密人设口吻，也不使用亲密称呼。保持克制自然，如实准确交付结果。`
  );
};

// ===== 3. 活人白话实时活动短语 & 归队叠放胶囊文案 =====

const DEFAULT_RUNNING_HUMAN_PHRASES: string[] = [
  '正在查资料…',
  '忙活任务中…',
  '整理思路中…',
  '核对信息中…',
];

interface HumanStatusRule {
  needles: string[];
  label: string;
}

const HUMAN_STATUS_RULES: HumanStatusRule[] = [
  { needles: ['web_search', 'search_web', 'tavily', 'serp', 'search', 'query', '搜索', '检索', '查资料', '查找'], label: '正在查资料…' },
  { needles: ['wm_', 'scrape_web', 'web_fetch', 'fetch_url', 'open_url', 'browser', 'browse', '网页', '页面', '浏览', '核对'], label: '翻网页核对中…' },
  { needles: ['memory_', 'episode', 'session_read', 'session_search', 'conversation_search', 'read_file', 'file_read', 'file_list', 'history', '记忆', '回忆', '翻记录', '读取'], label: '翻旧记录中…' },
  { needles: ['phone_', 'device_', 'virtual_display', 'tap', 'swipe', 'screen', '手机', '屏幕', '虚拟屏'], label: '操控页面中…' },
  { needles: ['calendar', 'eventkit', 'mail', 'email', 'reminder', 'contact', '日程', '邮件', '提醒', '备忘'], label: '翻日程邮件中…' },
  { needles: ['bash', 'shell', 'ssh_', 'terminal', 'exec', 'compile', 'test', 'code', '代码', '脚本', '终端'], label: '跑命令验证中…' },
  { needles: ['write', 'edit', 'save', 'summary', 'draft', 'organize', 'report', '整理', '汇总', '总结', '撰写'], label: '整理结果中…' },
  { needles: ['image', 'vision', 'ocr', 'photo', '图片', '识图'], label: '看图辨认中…' },
  { needles: ['subagent', 'spawn_agent', 'followup_task', 'council', '议会', '协同'], label: '拉帮手商量中…' },
  { needles: ['mcp_', 'skill', 'plugin', 'tool'], label: '调工具忙活中…' },
];

const stripStepCounterNoise = (raw: string): string =>
  raw
    .replace(/第\s*\d+\s*(?:\/\s*\d+\s*)?步[:：·\s]*/g, '')
    .replace(/\bstep\s*\d+(?:\s*\/\s*\d+)?[:：·\s]*/gi, '')
    .replace(/\b\d+\s*\/\s*\d+\b[:：·\s]*/g, '')
    .trim();

const isCleanShortChinesePhrase = (text: string): boolean => {
  if (text.length < 2 || text.length > 8) return false;
  if (/[_:/\\{}[\]()<>|"'`A-Za-z0-9]/.test(text)) return false;
  for (let i: number = 0; i < text.length; i++) {
    const code: number = text.charCodeAt(i);
    if ((code >= 0x4e00 && code <= 0x9fff) || (code >= 0x3400 && code <= 0x4dbf)) return true;
  }
  return false;
};

const mappedSemanticRunningPhrase = (raw: string): string | null => {
  const lower: string = raw.toLowerCase();
  for (const rule of HUMAN_STATUS_RULES) {
    if (rule.needles.some((needle: string): boolean => lower.includes(needle))) {
      return rule.label;
    }
  }
  return null;
};

export const subAgentHumanStatusPhrase = (
  status: string,
  rawDetail: string | null = null,
  latestToolOrStep: string | null = null,
  identity: string = '',
): string => {
  const s: string = status.trim().toLowerCase();
  if (s === 'completed' || s === 'succeeded') return '刚交卷';
  if (s === 'failed' || s === 'error') return '遇到点状况';
  if (s === 'timed_out' || s === 'timeout') return '超时收队了';
  if (s === 'cancelled' || s === 'canceled') return '先撤回了';
  if (s === 'interrupted') return '中途暂停了';
  if (s === 'approval_required') return '等你点个头';
  if (s === 'queued' || s === 'pending') {
    const combined: string = `${latestToolOrStep ?? ''} ${rawDetail ?? ''}`.toLowerCase();
    if (combined.includes('恢复') || combined.includes('resum')) return '准备接着干';
    if (combined.includes('外部') || combined.includes('external')) return '等那边回信';
    if (combined.includes('确认') || combined.includes('unknown')) return '核对结果中';
    return '排队准备中…';
  }

  const candidates: string[] = [];
  if (latestToolOrStep !== null && latestToolOrStep.trim().length > 0) candidates.push(latestToolOrStep.trim());
  if (rawDetail !== null && rawDetail.trim().length > 0) candidates.push(rawDetail.trim());

  for (const candidate of candidates) {
    if (isCleanShortChinesePhrase(candidate)) return candidate;
    const mapped: string | null = mappedSemanticRunningPhrase(candidate);
    if (mapped !== null) return mapped;
    const cleaned: string = stripStepCounterNoise(candidate);
    if (isCleanShortChinesePhrase(cleaned)) return cleaned;
  }

  const idx: number = stableSpriteHash(identity) % DEFAULT_RUNNING_HUMAN_PHRASES.length;
  return DEFAULT_RUNNING_HUMAN_PHRASES[idx];
};

export const subAgentCompactResultSummary = (text: string): string => {
  const head: string = text.slice(0, 100);
  const firstLine: string = (head.split(/\r?\n/)[0] ?? '').trim();
  const heading: string = firstLine.replace(/^[#*`\s>-]+|[#*`\s。.!！]+$/g, '').trim();
  if (heading.length > 0 && heading.length <= 7) return heading;
  return '已返回结果';
};

export const formatSubAgentReturnBatchPreviewNames = (
  items: SubAgentReturnBatchItem[],
  limit: number = 2,
): string[] => {
  if (limit <= 0) return [];
  const seen: Set<string> = new Set<string>();
  const out: string[] = [];
  for (const item of items) {
    const name: string = item.displayName.trim();
    if (name.length === 0 || seen.has(name)) continue;
    seen.add(name);
    out.push(name);
    if (out.length >= limit) break;
  }
  return out;
};

export const stackedSubAgentAvatarIdentities = (
  items: SubAgentReturnBatchItem[],
  limit: number = 4,
): string[] => {
  if (limit <= 0) return [];
  return items.slice(0, limit).map((item: SubAgentReturnBatchItem): string => item.avatarIdentity);
};

export const formatSubAgentReturnBatchTitle = (items: SubAgentReturnBatchItem[]): string => {
  if (items.length === 0) return '';
  const names: string[] = formatSubAgentReturnBatchPreviewNames(items, 2);
  if (items.length === 1) {
    const first: string = names.length > 0 ? names[0] : '帮手';
    return `${first}已归队`;
  }
  const joined: string = names.join('、');
  if (items.length > names.length) {
    return `${joined}等 ${items.length} 位帮手已归队`;
  }
  return `${joined} ${items.length} 位帮手已归队`;
};

export const formatSubAgentReturnBatchHeadline = (items: SubAgentReturnBatchItem[]): string => {
  const base: string = formatSubAgentReturnBatchTitle(items);
  if (base.length === 0) return '';
  return `${base} · 查看过程`;
};
