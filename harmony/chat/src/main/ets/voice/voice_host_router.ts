// voice_host_router.ts — 一通电话跨端无感调度（本机 / Mac / 云端）纯逻辑（纯 ArkTS，零 SDK 依赖）
// 原则：
// 1. 按用户口头点名动态决定「本次委派」的执行宿主，绝不改写持久化默认宿主设置；
// 2. 目标端未配对/不可用时，优雅返回口头提示并回退到本机执行。

export type VoiceHostTarget = 'local' | 'mac' | 'cloud';

export interface VoiceHostAvailability {
  macPaired: boolean;
  cloudPaired: boolean;
  gatewayName: string;
  gatewayId?: string;
  macGatewayName?: string;
  macGatewayId?: string;
  cloudGatewayName?: string;
  cloudGatewayId?: string;
  defaultHost: VoiceHostTarget;
}

export interface VoiceHostTargetMeta {
  gatewayId?: string;
  gatewayName: string;
}

export const resolveVoiceHostGatewayMeta = (
  target: 'mac' | 'cloud',
  availability: VoiceHostAvailability,
): VoiceHostTargetMeta => {
  if (target === 'mac') {
    const name: string = (availability.macGatewayName ?? '').trim() || availability.gatewayName.trim();
    const id: string | undefined = (availability.macGatewayId ?? '').trim().length > 0
      ? availability.macGatewayId?.trim()
      : availability.gatewayId;
    return { gatewayId: id, gatewayName: name };
  }
  const name: string = (availability.cloudGatewayName ?? '').trim() || availability.gatewayName.trim();
  const id: string | undefined = (availability.cloudGatewayId ?? '').trim().length > 0
    ? availability.cloudGatewayId?.trim()
    : availability.gatewayId;
  return { gatewayId: id, gatewayName: name };
};

export interface VoiceHostRoutePlan {
  requestedTarget: VoiceHostTarget | null;
  effectiveTarget: VoiceHostTarget;
  promptForExecution: string;
  fallbackSpokenNotice: string | null;
  changedFromDefault: boolean;
}

const MAC_PATTERNS: RegExp[] = [
  /(?:在|用|让|去|切到|交给|走)\s*(?:我的?\s*)?(?:mac(?:book)?(?![a-z])|电脑|苹果电脑|桌面端)/i,
  /\bon\s+(?:my\s+)?mac(?:book)?\b/i,
  /(?:mac|电脑)\s*(?:上|端|那边|这边)(?:帮我|查|跑|执行|看|处理|操作)/i,
];

const CLOUD_PATTERNS: RegExp[] = [
  /(?:在|用|让|去|切到|交给|走)\s*(?:我的?\s*)?(?:云端|云服务器|云主机|服务器)/i,
  /\b(?:on|in)\s+(?:the\s+)?cloud\b/i,
  /(?:云端|服务器)\s*(?:上|端|那边)(?:帮我|查|跑|执行|看|处理|操作)/i,
];

const LOCAL_PATTERNS: RegExp[] = [
  /(?:就在|在|用|切回|改回)\s*(?:本机|手机上|手机本地|本地)/i,
  /\b(?:locally|on\s+(?:this\s+)?phone|on\s+device)\b/i,
];

const matchesAny = (text: string, patterns: RegExp[]): boolean => {
  for (let i: number = 0; i < patterns.length; i++) {
    if (patterns[i].test(text)) return true;
  }
  return false;
};

export const detectRequestedVoiceHost = (text: string): VoiceHostTarget | null => {
  const clauses: string[] = text.split(/[，。；、,;!?！？\n]+/);
  let requested: VoiceHostTarget | null = null;
  let avoidsRemote: boolean = false;
  for (const clause of clauses) {
    const trimmed: string = clause.trim();
    const mac: boolean = matchesAny(trimmed, MAC_PATTERNS);
    const cloud: boolean = matchesAny(trimmed, CLOUD_PATTERNS);
    if ((mac || cloud) && /^(?:不要|不用|不在|不必|别|not\b|don't\b|do not\b)/i.test(trimmed)) {
      avoidsRemote = true;
    } else if (mac || cloud) {
      requested = mac && cloud ? 'local' : (mac ? 'mac' : 'cloud');
    } else if (matchesAny(trimmed, LOCAL_PATTERNS)) {
      requested = 'local';
    }
  }
  return requested ?? (avoidsRemote ? 'local' : null);
};

export const voiceHostDisplayName = (target: VoiceHostTarget, gatewayName: string = ''): string => {
  if (target === 'mac') {
    const trimmed: string = gatewayName.trim();
    return trimmed.length > 0 ? `Mac（${trimmed}）` : 'Mac';
  }
  if (target === 'cloud') return '云端';
  return '本机';
};

export const resolveVoiceHostRoute = (
  prompt: string,
  availability: VoiceHostAvailability,
): VoiceHostRoutePlan => {
  const trimmed: string = prompt.trim();
  const requested: VoiceHostTarget | null = detectRequestedVoiceHost(trimmed);
  const fallbackDefault: VoiceHostTarget = availability.defaultHost;

  if (requested === null) {
    const defaultIsPaired: boolean = fallbackDefault === 'local'
      || (fallbackDefault === 'mac' ? availability.macPaired : availability.cloudPaired);
    return {
      requestedTarget: null,
      effectiveTarget: defaultIsPaired ? fallbackDefault : 'local',
      promptForExecution: trimmed,
      fallbackSpokenNotice: null,
      changedFromDefault: !defaultIsPaired,
    };
  }

  if (requested === 'local') {
    return {
      requestedTarget: 'local',
      effectiveTarget: 'local',
      promptForExecution: trimmed,
      fallbackSpokenNotice: null,
      changedFromDefault: fallbackDefault !== 'local',
    };
  }

  if (requested === 'mac') {
    if (availability.macPaired) {
      return {
        requestedTarget: 'mac',
        effectiveTarget: 'mac',
        promptForExecution: trimmed,
        fallbackSpokenNotice: null,
        changedFromDefault: fallbackDefault !== 'mac',
      };
    }
    return {
      requestedTarget: 'mac',
      effectiveTarget: 'local',
      promptForExecution: trimmed,
      fallbackSpokenNotice: '当前没有可用的 Mac 网关，我会先处理本机能完成的部分。',
      changedFromDefault: fallbackDefault !== 'local',
    };
  }

  // requested === 'cloud'
  if (availability.cloudPaired) {
    return {
      requestedTarget: 'cloud',
      effectiveTarget: 'cloud',
      promptForExecution: trimmed,
      fallbackSpokenNotice: null,
      changedFromDefault: fallbackDefault !== 'cloud',
    };
  }
  return {
    requestedTarget: 'cloud',
    effectiveTarget: 'local',
    promptForExecution: trimmed,
    fallbackSpokenNotice: '当前没有可用的云端网关，我会先处理本机能完成的部分。',
    changedFromDefault: fallbackDefault !== 'local',
  };
};
