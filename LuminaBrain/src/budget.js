import { CONFIG } from './config.js';

/**
 * Token budget guard & per-player rate limiter for public chat.
 */
export class TokenBudget {
  constructor() {
    this.hourWindowStart = Date.now();
    this.dayWindowStart = Date.now();
    this.hourTokens = 0;
    this.dayTokens = 0;
    this.hardLimitNotified = false;
    this.playerLastTrigger = new Map();
  }

  _rollWindows() {
    const now = Date.now();
    if (now - this.hourWindowStart >= 3600_000) {
      this.hourWindowStart = now;
      this.hourTokens = 0;
      this.hardLimitNotified = false;
    }
    if (now - this.dayWindowStart >= 86400_000) {
      this.dayWindowStart = now;
      this.dayTokens = 0;
      this.hardLimitNotified = false;
    }
  }

  consumeHardLimitNotice() {
    if (this.hardLimitNotified) return false;
    this.hardLimitNotified = true;
    return true;
  }

  recordUsage(usage) {
    if (!usage) return;
    this._rollWindows();
    // Account for DeepSeek prompt cache hits (billed at 0.1x of uncached input tokens) so prefix caching
    // does not prematurely trigger the 80% soft throttle!
    const cacheHit = Number(
      usage.prompt_cache_hit_tokens ?? usage.prompt_tokens_details?.cached_tokens ?? 0
    );
    let effective;
    if (cacheHit > 0) {
      const prompt = Number(usage.prompt_tokens || 0);
      const cacheMiss = usage.prompt_cache_miss_tokens != null
        ? Number(usage.prompt_cache_miss_tokens)
        : Math.max(0, prompt - cacheHit);
      const completion = Number(usage.completion_tokens || 0);
      effective = Math.round(cacheHit * 0.1 + cacheMiss + completion);
    } else {
      effective = Number(usage.total_tokens || ((usage.prompt_tokens || 0) + (usage.completion_tokens || 0)));
    }
    this.hourTokens += effective;
    this.dayTokens += effective;
  }

  isSoftLimited() {
    this._rollWindows();
    return this.hourTokens >= CONFIG.hourlyTokenLimit * 0.8 || this.dayTokens >= CONFIG.dailyTokenLimit * 0.8;
  }

  /** True when a low-priority tactical turn can still spend soft budget. */
  canSpendSoft() {
    return !this.isSoftLimited();
  }

  isHardLimited() {
    this._rollWindows();
    return this.hourTokens >= CONFIG.hourlyTokenLimit || this.dayTokens >= CONFIG.dailyTokenLimit;
  }

  canPlayerTrigger(playerName, isAdmin) {
    if (isAdmin) return true;
    const now = Date.now();
    const prev = this.playerLastTrigger.get(playerName) || 0;
    if (now - prev < CONFIG.playerCooldownMs) return false;
    this.playerLastTrigger.set(playerName, now);
    return true;
  }

  summary() {
    this._rollWindows();
    return {
      hourTokens: this.hourTokens,
      hourLimit: CONFIG.hourlyTokenLimit,
      dayTokens: this.dayTokens,
      dayLimit: CONFIG.dailyTokenLimit
    };
  }
}
