// genui_planner — Visual & Autonomous Native/Live UI Planner 2.0
// 1:1 port of K/GenerativeUiPlanner.kt + GenerativeUiPromptCatalog.kt (amber-macos@63c4d354).
// Pure ArkTS, zero SDK deps.

import type { UIMessage, UIMessagePart } from './message.ts';
import {
  GENUI_DEFAULT_MAX_LIVE_CHARS,
  buildGenUiPromptGuidance,
} from './genui_contract.ts';

export const GENUI_FULL_HTML_RENDERER: string = 'full_html';
export const GENUI_LOCAL_RUNTIME_BASE: string = 'https://amberagent.local/full-html/';
export const GENUI_LOCAL_MOTION_URL: string = `${GENUI_LOCAL_RUNTIME_BASE}motion.min.js`;
export const GENUI_LOCAL_LUCIDE_URL: string = `${GENUI_LOCAL_RUNTIME_BASE}lucide.min.js`;
export const GENUI_LOCAL_THREE_URL: string = `${GENUI_LOCAL_RUNTIME_BASE}three.min.js`;

export interface GenerativeUiSetting {
  enabled: boolean;
  enableSemanticGeneration: boolean;
  enableToolDirectBinding: boolean;
  enableLiveWidgets: boolean;
  maxWidgetCodeChars: number;
  maxWidgetHeightDp: number;
  enableActions: boolean;
  enableStructuredRenderers: boolean;
  enableInteractiveCharts: boolean;
}

export const makeGenerativeUiSetting = (opts: Partial<GenerativeUiSetting> = {}): GenerativeUiSetting => ({
  enabled: opts.enabled ?? true,
  enableSemanticGeneration: opts.enableSemanticGeneration ?? true,
  enableToolDirectBinding: opts.enableToolDirectBinding ?? true,
  enableLiveWidgets: opts.enableLiveWidgets ?? true,
  maxWidgetCodeChars: opts.maxWidgetCodeChars ?? GENUI_DEFAULT_MAX_LIVE_CHARS,
  maxWidgetHeightDp: opts.maxWidgetHeightDp ?? 440,
  enableActions: opts.enableActions ?? true,
  enableStructuredRenderers: opts.enableStructuredRenderers ?? true,
  enableInteractiveCharts: opts.enableInteractiveCharts ?? true,
});

export type VisualRoute = 'DIAGRAM_WIDGET' | 'IMAGE_GEN' | 'SLIDES' | 'AMBIGUOUS_VISUAL' | 'PROSE';

export interface GenerativeUiWidgetRequirement {
  required: boolean;
  expectSlides: boolean;
  expectFullHtmlDeck: boolean;
}

export const NO_WIDGET_REQUIREMENT: GenerativeUiWidgetRequirement = {
  required: false,
  expectSlides: false,
  expectFullHtmlDeck: false,
};

export interface GenUiPlannerPromptOptions {
  setting: GenerativeUiSetting;
  messages: UIMessage[];
  hasImageGenTool?: boolean;
  media?: { references: (messages: UIMessage[]) => string[] };
  hasNativeUiTool?: boolean;
  allowGenUiFence?: boolean;
  hasCompetingPrimarySurface?: boolean;
  hasLiveWidgetTool?: boolean;
  allowLiveFence?: boolean;
}

const ROUTE_TAG_REGEX: RegExp = /\[ROUTE:(?:image|svg|diagram|slides)\]\n?/gi;

const NEGATED_VISUAL_REGEX: RegExp =
  /(?:不要|不需要|无需|不用|别)(?:再)?(?:给我)?(?:画|生成|制作|创建|输出|提供|展示)?(?:任何)?(?:的)?(?:流程图|架构图|示意图|图表|图片|图|可视化|幻灯片|ppt)|\b(?:no|without|skip|avoid)\s+(?:any\s+)?(?:diagrams?|charts?|visuals?|images?|slides?|ppt)\b|\b(?:do\s+not|don't)\s+(?:draw|create|generate|include|use|show)\s+(?:a\s+|any\s+)?(?:diagrams?|charts?|visuals?|images?|slides?|ppt)\b/gi;

const DIAGRAM_STRONG_KEYWORDS: ReadonlyArray<string> = [
  '流程图', '架构图', '组织图', '时序图', '思维导图', '结构图',
  '类图', '状态图', 'er 图', 'er图', '用例图', '活动图', '部署图',
  '树状图', '网络拓扑图', '拓扑图', '依赖图', '调用图', '数据流图',
  '甘特图', '燃尽图', '象限图',
  '家族树', '家谱图', '时间线', '时间轴', '鱼骨图', '韦恩图',
  'flowchart', 'flow chart', 'sequence diagram', 'class diagram',
  'state diagram', 'state machine', 'mind map', 'mindmap',
  'er diagram', 'uml', 'wireframe', 'schematic', 'swimlane',
  'org chart', 'tree diagram', 'dependency graph', 'call graph',
  'gantt', 'burndown', 'topology', 'family tree', 'timeline',
  'fishbone', 'venn diagram',
];
const DIAGRAM_STRONG_REGEX: RegExp = /\b(diagram|flowchart|schematic|wireframe|mindmap)\b/i;

const IMAGE_GEN_STRONG_KEYWORDS: ReadonlyArray<string> = [
  '照片', '摄影', '油画', '水彩', '水墨', '丙烯',
  '工笔', '国画', '壁画', '版画', '蜡笔',
  'photograph', 'photo of', 'oil painting', 'watercolor', 'watercolour',
  'ink painting', 'acrylic', 'sketch of', 'render of', '3d render',
  '写实风', '超写实', '高清照片', '真实感',
  'photorealistic', 'photoreal', 'hyperrealistic', 'lifelike',
  '动漫风', '动漫风格', '二次元', '二次元风格', '卡通风格',
  '赛博朋克', '蒸汽朋克',
  'anime style', 'manga style', 'ghibli', 'cyberpunk', 'steampunk',
  'pixar', 'disney style', 'fantasy art',
  '海报', '壁纸', '桌面壁纸', '概念图', '概念稿', '原画', '插画',
  '宣传画',
  'poster', 'cover art', 'wallpaper', 'concept art', 'concept design',
  'illustration', 'key visual', 'splash art',
  '风景图', '风景画', '肖像画', '写真照', '人物画像',
  'landscape painting', 'scenery', 'portrait', 'still life',
];
const IMAGE_GEN_STRONG_REGEX: RegExp =
  /\b(photo(?:s|graphs?|graphic)?\s+of|painting\s+of|render(?:ing)?\s+of|portrait\s+of|illustration\s+of)\b/i;

const STYLE_MODIFIER_REGEX: RegExp =
  /(?:(?:油画|水彩|水墨|工笔|国画|素描|动漫|二次元|卡通|赛博朋克|蒸汽朋克|国风|古风|未来主义|超写实|写实|概念|抽象|印象派|超现实|波普|涂鸦|蒸汽波|低多边形|3d|cg|c4d|blender|photorealistic|cartoon|anime|cyberpunk|steampunk|impressionist|surreal)风格|in the style of\s+\S+)/i;

const SLIDES_STRONG_KEYWORDS: ReadonlyArray<string> = [
  '幻灯片', 'ppt', 'slide deck', 'presentation deck', '演示文稿', '演示稿',
];
const GUIZANG_DECK_KEYWORDS: ReadonlyArray<string> = ['guizang', 'guizang-ppt', '归藏'];
const SLIDES_STRONG_REGEX: RegExp = /\b(slide\s*deck|presentation\s+deck|powerpoint)\b/i;

const GENERIC_VISUAL_KEYWORDS: ReadonlyArray<string> = [
  '画一下', '画一个', '画个', '画出', '画一张', '画一幅',
  '可视化', '做一张图', '做张图', '生成一张图', '生成张图',
  '简报', '演示',
];
const DATA_CHART = /折线图|柱状图|条形图|面积图|环形图|雷达图|迷你趋势图|高级图表|\b(?:line|bar|area|donut|radar) chart\b|\b(?:sparkline|vchart)\b/i;
const GENERIC_VISUAL_REGEX: RegExp = /\b(draw|sketch|chart|graph|visualize|visualise|plot)\b/i;

const PLAIN_TEXT_ONLY_REGEX: RegExp =
  /(?:只用文字|纯文本|只要文字|不用卡片|不要卡片|别用卡片|不要界面|不用界面|别给界面|不要交互|纯文字)|\b(?:plain\s+text|text\s+only|no\s+ui|no\s+cards?|no\s+widgets?)\b/i;

const CASUAL_GREETINGS: ReadonlySet<string> = new Set<string>([
  '你好', '您好', '嗨', '哈喽', '早', '早安', '早上好', '中午好', '下午好', '晚上好', '晚安',
  '谢谢', '感谢', '多谢', '好的', '好', '嗯', '嗯嗯', '行', '收到', '明白', '知道了', '没问题',
  'hello', 'hi', 'hey', 'thanks', 'thank you', 'ok', 'okay', 'got it', 'good morning', 'good night',
]);

const DECISION_OR_INTERACTIVE_CUES: ReadonlyArray<string> = [
  '预算', '方案', '对比', '比较', '取舍', '规划', '行程', '安排', '选', '挑', '推荐', '配置',
  '表单', '填', '计算', '算一下', '清单', '日程', '待办', '天气', '权衡', '计划',
  'budget', 'plan', 'compare', 'choose', 'option', 'itinerary', 'schedule', 'checklist', 'estimate', 'configure',
];

const SIMPLE_FACT_REGEX: RegExp =
  /^(?:什么是|谁是|哪年|几号|几点|多少|首都|定义|解释一下|翻译|what\s+is|who\s+is|when\s+was|where\s+is|define\s+|translate\s+)/i;

const TOOL_MEDIATED_KEYWORDS: ReadonlyArray<string> = [
  '@', 'subagent', 'skill', '技能', '插件', '使用工具', '用工具', '调用工具', '搜索工具',
  '委托', 'delegate', 'guizang', 'workspace', '/workspace', '读取文件', '分析文件',
  '根据文件', '这个文件', '附件', '读取', '搜索', '联网', '网页', '网址', 'http://', 'https://',
];

const latestUserText = (messages: UIMessage[]): string => {
  for (let i: number = messages.length - 1; i >= 0; i--) {
    if (messages[i].role !== 'user') continue;
    const chunks: string[] = [];
    for (const part of messages[i].parts) {
      if (part.type === 'text') chunks.push(part.text);
    }
    return chunks.join('\n').trim();
  }
  return '';
};

const containsAny = (haystack: string, needles: ReadonlyArray<string>): boolean => {
  for (const needle of needles) {
    if (haystack.includes(needle)) return true;
  }
  return false;
};

export const stripVisualRouteTagsForDisplay = (text: string): string =>
  text.replace(ROUTE_TAG_REGEX, '');

export const isGenUiToolMediatedRequest = (text: string): boolean =>
  containsAny(text.toLowerCase(), TOOL_MEDIATED_KEYWORDS);

export const classifyGenUiVisualRoute = (text: string): VisualRoute => {
  const lower: string = text.toLowerCase();
  if (lower.includes('[route:image]')) return 'IMAGE_GEN';
  if (lower.includes('[route:svg]') || lower.includes('[route:diagram]')) return 'DIAGRAM_WIDGET';
  if (lower.includes('[route:slides]')) return 'SLIDES';

  const routingText: string = lower.replace(NEGATED_VISUAL_REGEX, ' ');
  const imageGenStrong: boolean = containsAny(routingText, IMAGE_GEN_STRONG_KEYWORDS) ||
    IMAGE_GEN_STRONG_REGEX.test(routingText) ||
    STYLE_MODIFIER_REGEX.test(routingText);
  const diagramStrong: boolean = containsAny(routingText, DIAGRAM_STRONG_KEYWORDS) ||
    DIAGRAM_STRONG_REGEX.test(routingText);
  const guizangDeckStrong: boolean = containsAny(routingText, GUIZANG_DECK_KEYWORDS);
  const slidesStrong: boolean = containsAny(routingText, SLIDES_STRONG_KEYWORDS) ||
    SLIDES_STRONG_REGEX.test(routingText) ||
    guizangDeckStrong;

  if (guizangDeckStrong) return 'SLIDES';
  if (slidesStrong && !imageGenStrong) return 'SLIDES';
  if (imageGenStrong && diagramStrong) return 'DIAGRAM_WIDGET';
  if (diagramStrong) return 'DIAGRAM_WIDGET';
  if (imageGenStrong) return 'IMAGE_GEN';
  if (DATA_CHART.test(routingText)) return 'PROSE';
  if (containsAny(routingText, GENERIC_VISUAL_KEYWORDS) || GENERIC_VISUAL_REGEX.test(routingText)) {
    return 'AMBIGUOUS_VISUAL';
  }
  return 'PROSE';
};

export const isGenUiCasualOrSimpleFact = (lowerTrimmed: string): boolean => {
  const cleaned: string = lowerTrimmed.replace(/[。.!！?？~～ \n]+$/, '');
  if (cleaned.length === 0) return true;
  if (DATA_CHART.test(cleaned) && !SIMPLE_FACT_REGEX.test(cleaned)) return false;
  if (CASUAL_GREETINGS.has(cleaned)) return true;
  if (containsAny(cleaned, DECISION_OR_INTERACTIVE_CUES)) return false;
  if (SIMPLE_FACT_REGEX.test(cleaned) && cleaned.length <= 36) return true;
  return cleaned.length <= 8;
};

export const shouldOfferAutonomousNativeUi = (
  setting: GenerativeUiSetting,
  messages: UIMessage[],
  hasCompetingPrimarySurface: boolean = false,
): boolean => {
  if (!setting.enabled || !setting.enableSemanticGeneration || hasCompetingPrimarySurface) return false;
  const text: string = latestUserText(messages);
  if (text.length === 0) return false;
  if (classifyGenUiVisualRoute(text) !== 'PROSE') return false;
  const lower: string = text.toLowerCase().trim();
  if (PLAIN_TEXT_ONLY_REGEX.test(lower)) return false;
  if (isGenUiCasualOrSimpleFact(lower)) return false;
  return true;
};

export const shouldOfferAutonomousLiveWidget = (
  setting: GenerativeUiSetting,
  messages: UIMessage[],
  hasCompetingPrimarySurface: boolean = false,
): boolean => {
  if (!setting.enableLiveWidgets) return false;
  return shouldOfferAutonomousNativeUi(setting, messages, hasCompetingPrimarySurface);
};

export const genUiWidgetRequirement = (
  setting: GenerativeUiSetting,
  messages: UIMessage[],
): GenerativeUiWidgetRequirement => {
  if (!setting.enabled) return NO_WIDGET_REQUIREMENT;
  const text: string = latestUserText(messages);
  if (text.length === 0) return NO_WIDGET_REQUIREMENT;
  const route: VisualRoute = classifyGenUiVisualRoute(text);
  if (route === 'SLIDES') {
    return { required: true, expectSlides: true, expectFullHtmlDeck: true };
  }
  if (route === 'DIAGRAM_WIDGET') {
    return { required: true, expectSlides: false, expectFullHtmlDeck: false };
  }
  return NO_WIDGET_REQUIREMENT;
};

export const buildGenUiPlannerPrompt = (opts: GenUiPlannerPromptOptions): string => {
  const setting: GenerativeUiSetting = opts.setting;
  if (!setting.enabled) return '';
  const text: string = latestUserText(opts.messages);
  if (text.length === 0) return '';

  const hasImageGenTool: boolean = opts.hasImageGenTool ?? false;
  const hasNativeUiTool: boolean = opts.hasNativeUiTool ?? false;
  const allowGenUiFence: boolean = opts.allowGenUiFence ?? false;
  const hasCompetingPrimarySurface: boolean = opts.hasCompetingPrimarySurface ?? false;
  const hasLiveWidgetTool: boolean = opts.hasLiveWidgetTool ?? false;
  const allowLiveFence: boolean = opts.allowLiveFence ?? false;

  const route: VisualRoute = classifyGenUiVisualRoute(text);
  const toolMediated: boolean = isGenUiToolMediatedRequest(text);
  const lines: string[] = ['', '**Generative UI Planner**'];

  if (route === 'DIAGRAM_WIDGET') {
    if (toolMediated) {
      lines.push('The user asked for a visual artifact but also requested tools, skills, subagents, files, or external context.');
      lines.push('Use the requested tool/skill/subagent first. Do NOT create a widget for routing, progress, plan, or status summaries.');
      lines.push('Only emit a show-widget after the real tool/skill/subagent result exists and the widget is the final requested artifact.');
    } else {
      lines.push('The user asked for an SVG/vector visual, structural diagram, chart, or schematic. Emit a concise show-widget SVG block to answer.');
      lines.push('Start with one short sentence, then output the show-widget block immediately.');
      lines.push('Prefer widget_code SVG for streaming; avoid renderer/spec unless the answer truly needs an interactive chart.');
      lines.push('Keep the SVG inside its viewBox with 24px padding; do not draw outside the card.');
      lines.push('If the request asks for motion (动态/会动/animated), add SMIL or CSS animation inside widget_code.');
    }
  } else if (route === 'IMAGE_GEN') {
    if (hasImageGenTool) {
      lines.push('The user asked for a photographic / painted / illustrated image. Call the `generate_image` tool with a detailed English prompt.');
      lines.push('Specify subject, style, composition, lighting, mood. DO NOT emit a show-widget SVG — vector code cannot capture the depth and texture the user is asking for.');
      lines.push('After the tool returns, briefly comment on what was generated; offer to refine if appropriate.');
    } else {
      lines.push('The user asked for a photographic / painted image but no image-generation model is configured.');
      lines.push('Briefly tell them to set one in Settings → 模型 → 生图模型 (or per-assistant), then offer a quick SVG sketch as a temporary alternative if it would still be useful.');
    }
  } else if (route === 'SLIDES') {
    if (toolMediated) {
      lines.push('The user asked for a presentation/deck but also requested tools, skills, subagents, files, or external context.');
      lines.push('Use the requested tool/skill/subagent first. Do NOT create a widget for routing, progress, plan, or status summaries.');
      lines.push('After the real tool/skill/subagent result exists, the final artifact must be one full_html show-widget deck preview in the chat. Do NOT turn the deck into a MiniApp, a standalone webpage, or an ordinary HTML widget.');
    } else {
      lines.push(`The user asked for a multi-slide presentation / deck. Emit one show-widget with renderer "${GENUI_FULL_HTML_RENDERER}" and a complete HTML deck in spec.html, NOT an inline SVG.`);
    }
    lines.push(`All PPT/deck HTML previews use renderer "${GENUI_FULL_HTML_RENDERER}". This is the single full-featured HTML path for normal decks and guizang-style dynamic PPTs.`);
    lines.push('For full_html, spec.html must use `<div id="deck">` with `<section class="slide ...">` pages and AmberAgent local Motion/Lucide runtime URLs when those libraries are needed, not CDN scripts.');
    lines.push('Pick a sensible deck length (4-8 slides) unless the user specified a count. Use a complete HTML document with CSS and any needed inline JS.');
    lines.push('Keep slide content concise; each slide is one idea.');
  } else if (route === 'AMBIGUOUS_VISUAL') {
    lines.push('The user wants a visual but didn\'t specify the medium. Pick ONE of:');
    if (hasImageGenTool) {
      lines.push('  1. Call `generate_image` for photographic / painted / textured imagery (landscapes, characters, posters, illustrations, concept art).');
    }
    lines.push('  2. Emit a show-widget SVG for diagrams, charts, schematics, simple icons, line-art logos, and animated SVG requests (SMIL/CSS motion, no scripts).');
    lines.push('  3. Emit a show-widget renderer for slides if multi-slide presentation is the right form.');
    lines.push('Use the subject and any style cues in the request to decide. If genuinely 50/50, ask once: "想要矢量草图（精确、可编辑）还是生成的图像（纹理丰富、写实感）?"');
    if (toolMediated) {
      lines.push('If the user delegated to a tool/skill/subagent in the same message, run that first and only emit a visual when the visual itself is the final artifact.');
    }
  } else {
    const allowAutonomousNative: boolean = (hasNativeUiTool || allowGenUiFence) &&
      shouldOfferAutonomousNativeUi(setting, opts.messages, hasCompetingPrimarySurface);
    const allowAutonomousLive: boolean = (hasLiveWidgetTool || allowLiveFence) &&
      shouldOfferAutonomousLiveWidget(setting, opts.messages, hasCompetingPrimarySurface);
    if (allowAutonomousNative || allowAutonomousLive) {
      const refs = opts.media?.references(opts.messages) ?? [];
      if (refs.length) lines.push('本轮可用图片 mediaRef（依次） ' + refs.join(', '));
      lines.push(buildGenUiPromptGuidance({
        hasNativeTool: hasNativeUiTool && allowAutonomousNative,
        allowFenceFallback: allowGenUiFence && allowAutonomousNative,
        hasLiveTool: hasLiveWidgetTool && allowAutonomousLive,
        allowLiveFence: allowLiveFence && allowAutonomousLive,
      }));
    } else {
      lines.push('Answer in normal Markdown. Do NOT create a widget unless the user explicitly asks for a visual.');
    }
  }

  lines.push('Never put show-widget JSON, SVG, HTML, renderer/spec, or widget code in hidden reasoning/thinking content.');
  lines.push('Avoid decorative widgets, oversized hero layouts, repeated prose inside the graphic, and visuals that duplicate the surrounding answer.');
  return lines.join('\n');
};
