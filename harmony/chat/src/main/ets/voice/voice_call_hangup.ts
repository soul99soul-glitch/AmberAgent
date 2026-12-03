import type { VoiceCallEngineMode } from './voice_settings.ts';

// Each controller cancels this schedule when it tears down the call generation.
export class VoiceCallHangup {
  private generation: number = -1;
  private fallback: number = -1;
  private completion: number = -1;

  constructor(
    private readonly schedule: (action: () => void, delayMs: number) => number,
    private readonly cancel: (timer: number) => void,
    private readonly hangUp: (generation: number) => void,
  ) {}

  request(generation: number, mode: VoiceCallEngineMode): void {
    if (this.generation === generation) return;
    this.clear();
    this.generation = generation;
    this.fallback = this.schedule((): void => this.finish(generation), mode === 'cascaded' ? 9000 : 5000);
  }

  playbackFinished(generation: number, delayMs: number): void {
    if (this.generation !== generation || this.completion !== -1) return;
    this.completion = this.schedule((): void => this.finish(generation), delayMs);
  }

  playbackResumed(): void {
    if (this.completion !== -1) this.cancel(this.completion);
    this.completion = -1;
  }

  isPending(generation: number): boolean {
    return this.generation === generation;
  }

  clear(): void {
    this.generation = -1;
    if (this.fallback !== -1) this.cancel(this.fallback);
    this.fallback = -1;
    this.playbackResumed();
  }

  private finish(generation: number): void {
    if (this.generation !== generation) return;
    this.clear();
    this.hangUp(generation);
  }
}
