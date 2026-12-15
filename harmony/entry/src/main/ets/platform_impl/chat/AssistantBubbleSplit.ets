// AssistantBubbleSplit — 方案 A 显式 <amber-split/> 助手气泡分条、分段提交节流与剥离入口（与 @amber/chat-domain 共用单一真源）
export {
  ASSISTANT_BUBBLE_SPLIT_TAG,
  ASSISTANT_BUBBLE_SPLIT_PROMPT,
  SEGMENTED_STREAMING_COMMIT_THRESHOLDS,
  SEGMENTED_MAX_STREAMING_COMMITS_PER_BUBBLE,
  splitExplicitAssistantBubbles,
  splitCompletedExplicitAssistantBubbles,
  committedSegmentedReplyPrefix,
  splitCommittedSegmentedAssistantBubbles,
  stripAssistantBubbleSplitMarkers,
  isStandaloneAssistantBubbleSplitLine,
} from '@amber/chat-domain';
