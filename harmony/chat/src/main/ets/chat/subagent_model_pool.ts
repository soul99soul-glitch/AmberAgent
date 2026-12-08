// subagent_model_pool — 跨 Provider 模型池打散、并发槽位预占/释放与 422/429 单次换池重试（对齐 iOS IOSSubAgentModelPool）

import { extractProviderHttpStatus, isContentSafetyRejection } from './subagent_pixel_persona.ts';

export type SubAgentPoolFallbackReason = 'http_422_moderation' | 'http_429_rate_limit';

export interface SubAgentModelPoolCandidate {
  modelId: string;
  apiModelId: string;
  providerId: string;
}

export interface SubAgentModelPoolReservation {
  readonly modelId: string;
  readonly providerId: string;
  released: boolean;
}

export interface SubAgentPoolFallbackQuery {
  failedModelId: string;
  failedApiModelId?: string;
  failedProviderId: string;
  activeModelCounts?: Map<string, number>;
  activeProviderCounts?: Map<string, number>;
}

const sameId = (a: string, b: string): boolean => a.trim().toLowerCase() === b.trim().toLowerCase();

const mapCount = (map: Map<string, number> | undefined, key: string): number => {
  if (map === undefined) return 0;
  return map.get(key) ?? 0;
};

/**
 * 识别可触发单次换池重试的上游失败原因：
 * - HTTP 传输状态码优先：422 → http_422_moderation，429 → http_429_rate_limit，其他 4xx/5xx 一律不换池；
 * - 无明确状态码时，命中内容风控词或限流词才触发换池。
 */
export const subAgentPoolFallbackReason = (
  message: string | null | undefined,
  httpStatus: number | null = null,
): SubAgentPoolFallbackReason | null => {
  const trimmed: string = message?.trim() ?? '';
  const lower: string = trimmed.toLowerCase();

  const status: number | null = httpStatus ?? extractProviderHttpStatus(lower);
  if (status !== null) {
    if (status === 422) return 'http_422_moderation';
    if (status === 429) return 'http_429_rate_limit';
    return null;
  }
  if (lower.includes('nsurlerrordomain')) return null;

  if (isContentSafetyRejection(trimmed)) {
    return 'http_422_moderation';
  }
  if (
    lower.includes('rate limit') ||
    lower.includes('rate_limit') ||
    lower.includes('too many requests') ||
    lower.includes('resource_exhausted') ||
    lower.includes('quota exceeded')
  ) {
    return 'http_429_rate_limit';
  }
  return null;
};

interface CandidateScore {
  providerLoad: number;
  recentProviderRank: number;
  modelLoad: number;
  rotation: number;
}

const compareScores = (a: CandidateScore, b: CandidateScore): number => {
  if (a.providerLoad !== b.providerLoad) return a.providerLoad - b.providerLoad;
  if (a.recentProviderRank !== b.recentProviderRank) return a.recentProviderRank - b.recentProviderRank;
  if (a.modelLoad !== b.modelLoad) return a.modelLoad - b.modelLoad;
  return a.rotation - b.rotation;
};

export class SubAgentModelPool {
  private readonly reservedModelCounts: Map<string, number> = new Map<string, number>();
  private readonly reservedProviderCounts: Map<string, number> = new Map<string, number>();
  private recentProviderOrder: string[] = [];
  private roundRobinCursor: number = 0;

  reserve(candidate: SubAgentModelPoolCandidate): SubAgentModelPoolReservation {
    const reservation: SubAgentModelPoolReservation = {
      modelId: candidate.modelId,
      providerId: candidate.providerId,
      released: false,
    };
    this.reservedModelCounts.set(candidate.modelId, (this.reservedModelCounts.get(candidate.modelId) ?? 0) + 1);
    this.reservedProviderCounts.set(candidate.providerId, (this.reservedProviderCounts.get(candidate.providerId) ?? 0) + 1);
    return reservation;
  }

  release(reservation: SubAgentModelPoolReservation | null | undefined): void {
    if (reservation === null || reservation === undefined || reservation.released) return;
    reservation.released = true;
    this.decrement(this.reservedModelCounts, reservation.modelId);
    this.decrement(this.reservedProviderCounts, reservation.providerId);
  }

  reservedCountForModel(modelId: string): number {
    return this.reservedModelCounts.get(modelId) ?? 0;
  }

  reservedCountForProvider(providerId: string): number {
    return this.reservedProviderCounts.get(providerId) ?? 0;
  }

  select(
    candidates: SubAgentModelPoolCandidate[],
    activeModelCounts?: Map<string, number>,
    activeProviderCounts?: Map<string, number>,
  ): SubAgentModelPoolCandidate | null {
    if (candidates.length === 0) return null;
    const chosen: SubAgentModelPoolCandidate | null = this.pickBest(
      candidates, activeModelCounts, activeProviderCounts,
    );
    if (chosen === null) return null;
    this.roundRobinCursor = (this.roundRobinCursor + 1) % candidates.length;
    this.recordProviderSelection(chosen.providerId);
    return chosen;
  }

  /**
   * 遇 422/429 后选择换池候选：优先切换到不同 Provider，仅单 Provider 池时退化到同 Provider 的其他模型。
   */
  selectFallbackCandidate(
    candidates: SubAgentModelPoolCandidate[],
    query: SubAgentPoolFallbackQuery,
  ): SubAgentModelPoolCandidate | null {
    const remaining: SubAgentModelPoolCandidate[] = candidates.filter(
      (candidate: SubAgentModelPoolCandidate): boolean => {
        if (sameId(candidate.modelId, query.failedModelId)) return false;
        if (
          query.failedApiModelId !== undefined &&
          query.failedApiModelId.trim().length > 0 &&
          sameId(candidate.providerId, query.failedProviderId) &&
          sameId(candidate.apiModelId, query.failedApiModelId)
        ) {
          return false;
        }
        return true;
      },
    );
    if (remaining.length === 0) return null;

    const crossProvider: SubAgentModelPoolCandidate[] = remaining.filter(
      (candidate: SubAgentModelPoolCandidate): boolean => !sameId(candidate.providerId, query.failedProviderId),
    );
    const targetPool: SubAgentModelPoolCandidate[] = crossProvider.length > 0 ? crossProvider : remaining;
    const chosen: SubAgentModelPoolCandidate | null = this.pickBest(
      targetPool, query.activeModelCounts, query.activeProviderCounts,
    );
    if (chosen === null) return null;
    this.roundRobinCursor = (this.roundRobinCursor + 1) % Math.max(1, candidates.length);
    this.recordProviderSelection(chosen.providerId);
    return chosen;
  }

  private pickBest(
    candidates: SubAgentModelPoolCandidate[],
    activeModelCounts?: Map<string, number>,
    activeProviderCounts?: Map<string, number>,
  ): SubAgentModelPoolCandidate | null {
    if (candidates.length === 0) return null;
    const count: number = candidates.length;
    const start: number = this.roundRobinCursor % count;
    let best: SubAgentModelPoolCandidate = candidates[0];
    let bestScore: CandidateScore = this.score(candidates[0], 0, start, count, activeModelCounts, activeProviderCounts);
    for (let i: number = 1; i < count; i++) {
      const candidate: SubAgentModelPoolCandidate = candidates[i];
      const sc: CandidateScore = this.score(candidate, i, start, count, activeModelCounts, activeProviderCounts);
      if (compareScores(sc, bestScore) < 0) {
        best = candidate;
        bestScore = sc;
      }
    }
    return best;
  }

  private score(
    candidate: SubAgentModelPoolCandidate,
    originalIndex: number,
    start: number,
    candidateCount: number,
    activeModelCounts?: Map<string, number>,
    activeProviderCounts?: Map<string, number>,
  ): CandidateScore {
    const providerLoad: number =
      mapCount(activeProviderCounts, candidate.providerId) +
      (this.reservedProviderCounts.get(candidate.providerId) ?? 0);
    const recentIdx: number = this.recentProviderOrder.indexOf(candidate.providerId);
    const recentProviderRank: number = recentIdx >= 0 ? recentIdx + 1 : 0;
    const modelLoad: number =
      mapCount(activeModelCounts, candidate.modelId) +
      (this.reservedModelCounts.get(candidate.modelId) ?? 0);
    const rotation: number = (originalIndex - start + candidateCount) % candidateCount;
    return { providerLoad, recentProviderRank, modelLoad, rotation };
  }

  private recordProviderSelection(providerId: string): void {
    this.recentProviderOrder = this.recentProviderOrder.filter((id: string): boolean => id !== providerId);
    this.recentProviderOrder.push(providerId);
  }

  private decrement(map: Map<string, number>, key: string): void {
    const prev: number = map.get(key) ?? 0;
    if (prev <= 1) map.delete(key);
    else map.set(key, prev - 1);
  }
}
