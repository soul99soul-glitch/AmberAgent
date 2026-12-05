// top_bar_dynamic_slot.ts — 对话页右上角 40vp 统一液态玻璃动态位（7 态纯布尔优先级，零 LLM）
// 严格对齐 iOS / Android / 鸿蒙多端统一规范：
//   - 空闲态返回 null（顶栏右上 0vp 完全留空）
//   - 激活态最多返回 1 枚动态项，纯单色/单主题色线性图标，无文字、无缩略图、无数字徽标
//   - 仅 L1 审批带克制慢呼吸环；他端运行中可选 1.5vp 细主题色进度环

export type TopBarDynamicSlotKind =
  | 'approval'
  | 'emergency_stop'
  | 'retry_error'
  | 'handoff_ready'
  | 'foreground_dew'
  | 'whisper'
  | 'offscreen_artifact';

export type TopBarDynamicTintRole = 'accent' | 'error' | 'amber' | 'ink';

export interface TopBarDynamicSlotInput {
  // L1 审批（本地工具等待确认或异地待审批）
  hasPendingApproval: boolean;
  approvalDismissKey?: string;
  // L1 急停（设备接管 / 远程控制运行中）
  hasDeviceControlRunning: boolean;
  emergencyStopDismissKey?: string;
  // L1 可恢复失败重试
  hasRecoverableFailure: boolean;
  retryErrorDismissKey?: string;
  // L2 跨端顺手接力（实时 handoff.created / relay.created / 3 分钟内他端新鲜 checkpoint）
  hasHandoffReady: boolean;
  handoffDismissKey?: string;
  handoffRemoteRunning?: boolean;
  // L2 15 秒切回露珠（切回前台 15–20s 内捕捉到剪贴板新内容或刚截屏，且用户尚未开始输入）
  hasForegroundDew: boolean;
  foregroundDewIsImage?: boolean;
  foregroundDewDismissKey?: string;
  // L2 Amber 悄悄话（proactive.whisper / 后台唤醒落回 / 刚挂断 >20s 语音通话可整理纪要）
  hasWhisper: boolean;
  whisperDismissKey?: string;
  // L3 滚出视口的高价值成品
  hasOffscreenArtifact: boolean;
  offscreenArtifactDismissKey?: string;
  // 已上滑收起/忽略的项（直到新 key 出现才重新激活）
  dismissedKeys?: ReadonlySet<string>;
}

export interface TopBarDynamicSlotModel {
  kind: TopBarDynamicSlotKind;
  priorityLevel: 1 | 2 | 3;
  iconName: string;
  tintRole: TopBarDynamicTintRole;
  breathingRing: boolean;
  progressRing: boolean;
  dismissKey: string;
  accessibilityText: string;
}

const isDismissed = (key: string, dismissed?: ReadonlySet<string>): boolean => {
  if (dismissed === undefined || key.length === 0) return false;
  return dismissed.has(key);
};

/**
 * 纯布尔 7 态优先级解析（同一时间最多返回 1 枚；全部不满足或均已收起则返回 null）。
 */
export const resolveTopBarDynamicSlot = (input: TopBarDynamicSlotInput): TopBarDynamicSlotModel | null => {
  const dismissed: ReadonlySet<string> | undefined = input.dismissedKeys;

  // 1. L1 审批（主题强调色 + 慢呼吸环）
  if (input.hasPendingApproval) {
    const key: string = input.approvalDismissKey ?? 'approval:active';
    if (!isDismissed(key, dismissed)) {
      return {
        kind: 'approval',
        priorityLevel: 1,
        iconName: 'shield',
        tintRole: 'accent',
        breathingRing: true,
        progressRing: false,
        dismissKey: key,
        accessibilityText: '有待确认的审批操作，轻点处理，上滑收起',
      };
    }
  }

  // 2. L1 急停（设备接管 / 远程控制运行中，红）
  if (input.hasDeviceControlRunning) {
    const key: string = input.emergencyStopDismissKey ?? 'emergency_stop:active';
    if (!isDismissed(key, dismissed)) {
      return {
        kind: 'emergency_stop',
        priorityLevel: 1,
        iconName: 'ban',
        tintRole: 'error',
        breathingRing: false,
        progressRing: true,
        dismissKey: key,
        accessibilityText: '设备控制运行中，轻点立即停止',
      };
    }
  }

  // 3. L1 可恢复失败重试（暖橙）
  if (input.hasRecoverableFailure) {
    const key: string = input.retryErrorDismissKey ?? 'retry_error:active';
    if (!isDismissed(key, dismissed)) {
      return {
        kind: 'retry_error',
        priorityLevel: 1,
        iconName: 'retry',
        tintRole: 'amber',
        breathingRing: false,
        progressRing: false,
        dismissKey: key,
        accessibilityText: '操作遇到可恢复错误，轻点重试，上滑收起',
      };
    }
  }

  // 4. L2 跨端顺手接力（他端运行中可选 1.5vp 细主题色进度环）
  if (input.hasHandoffReady) {
    const key: string = input.handoffDismissKey ?? 'handoff_ready:active';
    if (!isDismissed(key, dismissed)) {
      return {
        kind: 'handoff_ready',
        priorityLevel: 2,
        iconName: 'share',
        tintRole: 'accent',
        breathingRing: false,
        progressRing: input.handoffRemoteRunning === true,
        dismissKey: key,
        accessibilityText: '其他设备有可接续的对话或文件，轻点预览接续，上滑收起',
      };
    }
  }

  // 5. L2 15 秒切回露珠（剪贴板新内容 / 刚截屏）
  if (input.hasForegroundDew) {
    const key: string = input.foregroundDewDismissKey ?? 'foreground_dew:active';
    if (!isDismissed(key, dismissed)) {
      return {
        kind: 'foreground_dew',
        priorityLevel: 2,
        iconName: input.foregroundDewIsImage === true ? 'image' : 'clipboard',
        tintRole: 'ink',
        breathingRing: false,
        progressRing: false,
        dismissKey: key,
        accessibilityText: input.foregroundDewIsImage === true
          ? '检测到刚截取的屏幕图片，轻点插入输入框，上滑收起'
          : '检测到剪贴板新内容，轻点插入输入框，上滑收起',
      };
    }
  }

  // 6. L2 Amber 悄悄话（proactive.whisper / 后台唤醒 / >20s 语音纪要）
  if (input.hasWhisper) {
    const key: string = input.whisperDismissKey ?? 'whisper:active';
    if (!isDismissed(key, dismissed)) {
      return {
        kind: 'whisper',
        priorityLevel: 2,
        iconName: 'spark',
        tintRole: 'accent',
        breathingRing: false,
        progressRing: false,
        dismissKey: key,
        accessibilityText: 'Amber 有一条悄悄话提醒，轻点展开查看，上滑收起',
      };
    }
  }

  // 7. L3 滚出视口的高价值成品
  if (input.hasOffscreenArtifact) {
    const key: string = input.offscreenArtifactDismissKey ?? 'offscreen_artifact:active';
    if (!isDismissed(key, dismissed)) {
      return {
        kind: 'offscreen_artifact',
        priorityLevel: 3,
        iconName: 'box',
        tintRole: 'ink',
        breathingRing: false,
        progressRing: false,
        dismissKey: key,
        accessibilityText: '直达本对话中滚出视口的成品，上滑收起',
      };
    }
  }

  return null;
};
