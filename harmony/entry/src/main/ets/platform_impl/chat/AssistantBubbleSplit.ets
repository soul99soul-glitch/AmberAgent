// AssistantBubbleSplit — 方案 A 显式 <amber-split/> 助手气泡分条与剥离入口（与 @amber/chat-domain 共用单一真源）
export {
  ASSISTANT_BUBBLE_SPLIT_TAG,
  ASSISTANT_BUBBLE_SPLIT_PROMPT,
  splitExplicitAssistantBubbles,
  splitCompletedExplicitAssistantBubbles,
  stripAssistantBubbleSplitMarkers,
  isStandaloneAssistantBubbleSplitLine,
} from '@amber/chat-domain';
